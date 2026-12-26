"""Saved Android walks and collections of them, backed by the existing fingerprint map."""

from __future__ import annotations

import json
from collections import defaultdict
from contextlib import suppress
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

from enodia.draw import live_map
from enodia.fingerprint import Fingerprint, outing_token, read_map
from enodia.netlog import SeenNetwork, network_to_json, new_outing, read_log
from enodia.streets import Line, StreetMap, read_streets


@dataclass(frozen=True)
class SavedMap:
    key: str
    name: str
    walks: tuple[str, ...]
    date: float


class Library:
    def __init__(self, root: Path) -> None:
        self.root = root
        self.fingerprints: dict[str, list[Fingerprint]] = defaultdict(list)
        for one in read_map(root / "fingerprints.jsonl"):
            token = outing_token(one.outing)
            if token:
                self.fingerprints[token].append(one)

        self.maps = {}
        for token, fingerprints in self.fingerprints.items():
            picture = root / "walks" / token / "map.svg"
            if picture.is_file():
                first = fingerprints[0]
                when = first.time or datetime.fromtimestamp(picture.stat().st_mtime).astimezone()
                label = f"{when:%d/%m/%Y %H:%M} · {first.place.name_from}"
                self.maps[token] = SavedMap(token, label, (token,), when.timestamp())

        walks = set(self.maps)
        for record in (root / "maps").glob("union-*.json"):
            with suppress(OSError, ValueError, TypeError, KeyError):
                fields = json.loads(record.read_text(encoding="utf-8"))
                sources = tuple(dict.fromkeys(fields["walks"]))
                if len(sources) > 1 and set(sources) <= walks:
                    self.maps[record.stem] = SavedMap(
                        record.stem, str(fields["name"]), sources, record.stat().st_mtime
                    )

    def get(self, key: str) -> SavedMap:
        if key not in self.maps:
            raise ValueError("El mapa guardado no está disponible.")
        return self.maps[key]

    def merge(self, keys: list[str], name: str) -> str:
        sources = tuple(dict.fromkeys(walk for key in keys for walk in self.get(key).walks))
        if len(sources) < 2:
            raise ValueError("Elegí mapas que incluyan al menos dos recorridos distintos.")
        for existing in self.maps.values():
            if set(existing.walks) == set(sources):
                return existing.key

        key = "union-" + new_outing()
        target = self.root / "maps" / (key + ".json")
        target.parent.mkdir(parents=True, exist_ok=True)
        label = name.strip() or f"Mapa combinado · {len(sources)} recorridos"
        pending = target.with_suffix(".tmp")
        pending.write_text(json.dumps({"name": label, "walks": sources}), encoding="utf-8")
        pending.replace(target)
        return key

    def content(self, sources: tuple[str, ...]) -> tuple[list[Fingerprint], StreetMap, list[Line]]:
        fingerprints = [one for walk in sources for one in self.fingerprints[walk]]
        drawings = [read_streets(self.root / "walks" / walk / "streets.jsonl") for walk in sources]
        streets = StreetMap(
            roads=tuple(dict.fromkeys(road for drawn in drawings for road in drawn.roads)),
            buildings=tuple(
                dict.fromkeys(shape for drawn in drawings for shape in drawn.buildings)
            ),
            water=tuple(dict.fromkeys(shape for drawn in drawings for shape in drawn.water)),
            rivers=tuple(dict.fromkeys(shape for drawn in drawings for shape in drawn.rivers)),
            parks=tuple(dict.fromkeys(shape for drawn in drawings for shape in drawn.parks)),
        )
        routes = [
            tuple(
                place
                for one in self.fingerprints[walk]
                if (place := one.place.coordinates) is not None
            )
            for walk in sources
        ]
        return fingerprints, streets, routes


def list_maps(data: str) -> str:
    library = Library(Path(data))
    return json.dumps(
        [
            {"id": one.key, "name": one.name, "walks": len(one.walks)}
            for one in sorted(library.maps.values(), key=lambda one: one.date, reverse=True)
        ],
        ensure_ascii=False,
    )


def merge_maps(data: str, keys: str, name: str) -> str:
    return Library(Path(data)).merge(json.loads(keys), name)


def svg_page(picture: str) -> str:
    return (
        '<!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">'
        "<style>body{margin:0}svg{display:block;width:100%;height:auto}</style>" + picture
    )


def open_map(data: str, key: str) -> str:
    root = Path(data)
    library = Library(root)
    saved = library.get(key)
    if len(saved.walks) == 1:
        return svg_page((root / "walks" / saved.walks[0] / "map.svg").read_text(encoding="utf-8"))
    known, streets, routes = library.content(saved.walks)
    return live_map(known, None, (), saved.name, streets, None, routes=routes)


def map_networks(data: str, key: str) -> str:
    root = Path(data)
    library = Library(root)
    latest: dict[str, SeenNetwork] = {}
    scans = [
        scan
        for walk in library.get(key).walks
        for scan in read_log(root / "walks" / walk / "wifi.jsonl")
        if scan.is_scan and scan.time is not None
    ]
    for scan in sorted(scans, key=lambda scan: scan.time.timestamp() if scan.time else 0):
        latest.update((network.key, network) for network in scan.networks if network.identified)
    return json.dumps([network_to_json(network) for network in latest.values()], ensure_ascii=False)
