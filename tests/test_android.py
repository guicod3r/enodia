import json

import pytest

from enodia import android
from enodia.fingerprint import read_map
from enodia.geotag import read_gps
from enodia.netlog import read_log

WALL_MS = 1_800_000_000_000
START_US = 10_000_000


def access_point(index, heard):
    return {
        "bssid": f"02:00:00:00:00:{index:02x}",
        "ssid": f"Wi-Fi {index}",
        "timestamp": heard,
        "frequency": 2412,
        "rssi": -56,
        "capabilities": "[WPA2-PSK-CCMP][ESS]",
    }


def test_android_scan_retains_new_sightings_without_claiming_sweep_coverage():
    wifi = android.AndroidWifi(START_US)
    rows = [
        access_point(1, START_US - 2),
        access_point(2, START_US + 500_000),
        access_point(2, START_US + 250_000),
        access_point(3, START_US + 250_000),
    ]
    now = START_US + 600_000
    record = wifi.observe(json.dumps(rows), now, WALL_MS, 1)

    assert record is not None
    assert record.boottime == 10.5
    assert record.time.timestamp() == pytest.approx(WALL_MS / 1_000 - 0.1)
    assert record.swept == frozenset()
    assert [(ap.ssid, ap.seen_ms_ago, ap.security) for ap in record.networks] == [
        ("Wi-Fi 2", 0, "psk"),
        ("Wi-Fi 3", 250, "psk"),
    ]
    assert wifi.observe(json.dumps(rows), now, WALL_MS, 2) is None


def road(name, points):
    return {
        "type": "way",
        "tags": {"highway": "residential", "name": name},
        "geometry": [{"lat": lat, "lon": lon} for lat, lon in points],
    }


def test_android_captures_builds_and_guides_with_saved_map(tmp_path, monkeypatch):
    lat, lon = -34.9, -56.2
    crossings = [lon, lon + 0.0009, lon + 0.0018]
    roads = [road("Avenida Enodia", [(lat, x) for x in crossings])]
    roads += [
        road(name, [(lat - 0.0005, x), (lat, x), (lat + 0.0005, x)])
        for name, x in zip(("Calle Uno", "Calle Dos", "Calle Tres"), crossings, strict=True)
    ]
    requests = []

    def overpass(query, **_):
        requests.append(query)
        if len(requests) == 1:
            raise OSError("sin conexión")
        return {"elements": roads}

    monkeypatch.setattr(android, "post_overpass", overpass)
    capture = android.Capture(str(tmp_path), START_US)
    for second in range(1, 121):
        now = START_US + second * 1_000_000
        wall = WALL_MS + second * 1_000
        assert capture.gps(lat, lon + second * 0.000015, 4, now - 20_000, now, wall)
        if second % 5 == 0:
            group = range(1, 7) if second < 60 else range(7, 13)
            rows = json.dumps([access_point(i, now - 10_000) for i in group])
            assert capture.observe(rows, now, wall) == 6

    scans = read_log(capture.walk / "wifi.jsonl")
    fixes = read_gps(capture.walk / "gps.jsonl")
    assert scans[0].boot_id == fixes[0].boot_id
    assert len(scans) == 24
    with pytest.raises(OSError, match="sin conexión"):
        capture.finish()
    assert android.pending_walk(str(tmp_path)) == capture.walk
    picture = android.retry_map(str(tmp_path))
    assert "Avenida Enodia" in picture
    assert "<svg" in picture
    assert "02:00:" not in "".join(requests)
    assert android.pending_walk(str(tmp_path)) is None

    fingerprint_path = tmp_path / "fingerprints.jsonl"
    known = read_map(fingerprint_path)
    assert len(known) >= 12
    assert all(point.place.coordinates is not None for point in known)
    assert capture.finish() == picture
    assert read_map(fingerprint_path) == known

    started = START_US + 130_000_000
    guide = android.Guide(str(tmp_path), started)
    rows = json.dumps([access_point(i, started + 500_000) for i in range(1, 7)])
    page = guide.observe(rows, started + 600_000, WALL_MS + 130_600)
    assert page is not None
    assert "Avenida Enodia" in page
    assert "Sin coincidencia en el mapa" not in page
    assert 'http-equiv="refresh"' not in page
    assert guide.observe(rows, started + 700_000, WALL_MS + 130_700) is None
    assert len(requests) == 2  # The locator and a retried build use the saved geometry.
