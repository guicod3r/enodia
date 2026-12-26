"""Android sensor data in Enodia's log, then the same mapping and locating as on Linux."""

from __future__ import annotations

import json
from collections import deque
from dataclasses import replace
from datetime import datetime
from pathlib import Path

from enodia.crossings import notebook_from_gps, notebook_text
from enodia.draw import live_map, svg_map
from enodia.fingerprint import InView, LiveRun, Pace, add_outing, read_map
from enodia.geocode import around, drawn_surroundings, post_overpass, surroundings_query
from enodia.geotag import read_gps
from enodia.netlog import (
    SCAN_EVENT,
    LogRecord,
    NetworkLog,
    address,
    network_from_json,
    new_outing,
    number,
)
from enodia.reconcile import reconcile
from enodia.streets import StreetMap, read_streets, write_streets
from enodia.track import GpsTrack


def _moment(wall_ms: int, now_us: int, heard_us: int) -> datetime:
    return datetime.fromtimestamp(wall_ms / 1_000 - (now_us - heard_us) / 1_000_000).astimezone()


def _security(capabilities: str) -> str | None:
    tags = capabilities.upper()
    if "EAP" in tags:
        return "8021x"
    if "PSK" in tags or "SAE" in tags:
        return "psk"
    if "WEP" in tags:
        return "wep"
    if any(tag in tags for tag in ("OWE", "WPA", "RSN", "WAPI", "DPP")):
        return "secured"
    return "open" if "[ESS]" in tags else None


class AndroidWifi:
    """A scan broadcast can include cached BSS entries. Each timestamp counts only once."""

    def __init__(self, started_us: int) -> None:
        self.latest = started_us

    def observe(self, payload: str, now_us: int, wall_ms: int, cycle: int) -> LogRecord | None:
        changed = {}
        for row in json.loads(payload):
            bssid = address(row.get("bssid"))
            heard = row.get("timestamp")
            if not bssid or type(heard) is not int or not self.latest < heard <= now_us:
                continue
            if bssid not in changed or heard > changed[bssid]["timestamp"]:
                changed[bssid] = row
        if not changed:
            return None
        self.latest = max(row["timestamp"] for row in changed.values())
        return LogRecord(
            SCAN_EVENT,
            time=_moment(wall_ms, now_us, self.latest),
            boottime=self.latest / 1_000_000,
            cycle=cycle,
            interface="android",
            # The API reports observations, with no independent record of sweep coverage.
            # The matcher can still compare the frequencies of the APs actually heard.
            swept=frozenset(),
            networks=[
                network_from_json(
                    {
                        "ssid": row.get("ssid"),
                        "bssid": bssid,
                        "frequency": row.get("frequency"),
                        "signal_dbm": row.get("rssi"),
                        "security": _security(row.get("capabilities") or ""),
                        "seen_ms_ago": (self.latest - row["timestamp"]) // 1_000,
                    }
                )
                for bssid, row in changed.items()
            ],
        )


class Capture:
    """Write a walk's Wi-Fi and GPS via Android's shared elapsed-realtime clock."""

    def __init__(self, data: str, started_us: int) -> None:
        self.root = Path(data)
        self.wifi = AndroidWifi(started_us)
        self.cycle = 0
        self.last_fix = started_us
        # Each capture has its own clock identity, including across app or device restarts.
        outing = new_outing()
        self.walk = self.root / "walks" / outing
        self.walk.mkdir(parents=True)
        self.log = NetworkLog(self.walk / "wifi.jsonl")
        self.log.outing = outing

    def observe(self, payload: str, now_us: int, wall_ms: int) -> int:
        scan = self.wifi.observe(payload, now_us, wall_ms, self.cycle + 1)
        if scan is None:
            return 0
        self.log.write(replace(scan, outing=self.log.outing, boot_id=self.log.outing))
        self.cycle += 1
        return len(scan.networks)

    def gps(
        self, lat: float, lon: float, accuracy: float, fixed_us: int, now_us: int, wall_ms: int
    ) -> bool:
        latitude, longitude = number(lat, -90, 90), number(lon, -180, 180)
        if latitude is None or longitude is None or not self.last_fix < fixed_us <= now_us:
            return False
        fix = {
            "class": "TPV",
            "mode": 2,
            "lat": latitude,
            "lon": longitude,
            "eph": number(accuracy, 0),
            "time": _moment(wall_ms, now_us, fixed_us).isoformat(),
            "received": _moment(wall_ms, now_us, now_us).isoformat(),
            "received_boottime": now_us / 1_000_000,
            "boot_id": self.log.outing,
        }
        with (self.walk / "gps.jsonl").open("a", encoding="utf-8") as target:
            target.write(json.dumps(fix) + "\n")
        self.last_fix = fixed_us
        return True

    def finish(self) -> str:
        return build_map(self.root, self.walk)


def pending_walk(data: str) -> Path | None:
    walks = (
        (wifi.stat().st_mtime, wifi.parent)
        for wifi in (Path(data) / "walks").glob("*/wifi.jsonl")
        if (wifi.parent / "gps.jsonl").is_file() and not (wifi.parent / "map.svg").is_file()
    )
    latest = max(walks, default=None)
    return None if latest is None else latest[1]


def retry_map(data: str) -> str:
    walk = pending_walk(data)
    if walk is None:
        raise ValueError("No hay un recorrido pendiente con datos de Wi-Fi y GPS.")
    return build_map(Path(data), walk)


def build_map(root: Path, walk: Path) -> str:
    wifi, gps = walk / "wifi.jsonl", walk / "gps.jsonl"
    if not wifi.exists():
        raise ValueError("Android no entregó observaciones Wi-Fi nuevas durante el recorrido.")
    fixes = read_gps(gps) if gps.exists() else []
    if len(fixes) < 2:
        raise ValueError("Se necesitan al menos dos posiciones GPS para construir el mapa.")

    geometry = walk / "streets.jsonl"
    if geometry.is_file():
        drawn = read_streets(geometry)
    else:
        bounds = around([(fix.lat, fix.lon) for fix in fixes])
        osm = post_overpass(surroundings_query(bounds), timeout=50, waits=(5,))
        drawn = drawn_surroundings(osm["elements"])
        if not drawn.roads:
            raise ValueError(
                "OpenStreetMap no devolvió calles con nombre en la zona del recorrido."
            )
        partial = geometry.with_suffix(".tmp")
        write_streets(partial, drawn)
        partial.replace(geometry)

    streets = replace(drawn, streets=drawn.roads)
    notebook = walk / "walk.notebook.txt"
    if not notebook.exists():
        found = notebook_from_gps(wifi, gps, streets)
        if len(found.crossed) < 2:
            raise ValueError(
                "El GPS y OpenStreetMap deben identificar al menos dos cruces con nombre."
            )
        partial = notebook.with_suffix(".tmp")
        partial.write_text(notebook_text(found.crossed), encoding="utf-8")
        partial.replace(notebook)
    result = reconcile(wifi, notebook, streets=streets, gps=GpsTrack(gps))
    picture = svg_map(result, drawn)
    if picture is None or not result.placed:
        raise ValueError("No hubo observaciones Wi-Fi entre los cruces identificados.")

    add_outing(root / "fingerprints.jsonl", result)
    output = walk / "map.svg"
    partial = output.with_suffix(".tmp")
    partial.write_text(picture, encoding="utf-8")
    partial.replace(output)
    return (
        '<!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">'
        "<style>body{margin:0}svg{display:block;width:100%;height:auto}</style>" + picture
    )


class Guide:
    """Feed Android Wi-Fi scans into Enodia's live fingerprint locator."""

    def __init__(self, data: str, started_us: int) -> None:
        root = Path(data)
        self.known = read_map(root / "fingerprints.jsonl")
        if not self.known:
            raise ValueError("Primero generá un mapa con Mapear.")
        maps = [
            read_streets(p.parent / "streets.jsonl") for p in (root / "walks").glob("*/map.svg")
        ]
        self.streets = StreetMap(
            roads=tuple(dict.fromkeys(road for drawn in maps for road in drawn.roads)),
            buildings=tuple(dict.fromkeys(shape for drawn in maps for shape in drawn.buildings)),
            water=tuple(dict.fromkeys(shape for drawn in maps for shape in drawn.water)),
            rivers=tuple(dict.fromkeys(shape for drawn in maps for shape in drawn.rivers)),
            parks=tuple(dict.fromkeys(shape for drawn in maps for shape in drawn.parks)),
        )
        self._pending: deque[InView] = deque()
        self._recent: deque[tuple[float, float]] = deque(maxlen=12)
        self.wifi = AndroidWifi(started_us)
        run = LiveRun(self.known, Pace.of(self.known))
        self.steps = run.follow(iter(self._pending.popleft, None), lambda: self.wifi.latest / 1e6)

    def preview(self) -> str:
        return live_map(self.known, None, (), "Esperando un escaneo Wi-Fi", self.streets, None)

    def observe(self, payload: str, now_us: int, wall_ms: int) -> str | None:
        scan = self.wifi.observe(payload, now_us, wall_ms, 1)
        if scan is None:
            return None
        self._pending.append(InView(scan.networks, scan.swept))
        step = next(self.steps)
        shown = step.shown
        if shown is not None and (place := shown.place.coordinates) is not None:
            self._recent.append(place)
        said = "Sin coincidencia en el mapa" if shown is None else shown.place.describe()
        if shown is not None and step.found is None:
            said = f"Última posición estimada · {said}"
        return live_map(self.known, shown, tuple(self._recent), said, self.streets, None)
