#!/usr/bin/env python3
"""Сборка слоя автомобильных тоннелей из OSM-вырезки.

Данные: © участники OpenStreetMap, ODbL 1.0. Слой — производная база данных, поэтому
распространяется под ODbL с указанием «© OpenStreetMap contributors» (показывается в приложении).
Вырезка без аккаунта: https://download.geofabrik.de/russia/central-fed-district-latest.osm.pbf

Берутся только проезжие дороги с tunnel=yes или tunnel=building_passage.
Не входят: пешеходные тоннели, subway/railway, пути МЦК, крытые галереи без признака тоннеля.

Использование (нужен pyosmium: pip install osmium):
  python3 build_tunnels.py central-fed-district-latest.osm.pbf BK-PHENIX-tunnels-moscow.bin.gz

Рамка по умолчанию совпадает с дорожным графом: Москва и ближнее Подмосковье
(55.20–56.25° с. ш., 36.80–38.50° в. д.). Другая рамка: --bbox ЮГ,ЗАПАД,СЕВЕР,ВОСТОК.

Формат (big-endian, затем gzip): b"BKTN", версия int32 = 1, число тоннелей int32;
для каждого тоннеля: число точек int32 (>= 2), затем пары широта·1e6 int32, долгота·1e6 int32.

Файл в git и в APK не кладётся: его кладут на сервер владельца рядом с картой и дорогами
и добавляют в манифест ресурсов (kind=tunnels). Приложение скачивает файл по SHA-256
или импортирует вручную, как дорожный граф.
"""
import gzip
import io
import math
import struct
import sys

import osmium

LAT = (55.20, 56.25)
LON = (36.80, 38.50)
CAR = {
    "motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential",
    "living_street", "service", "road", "motorway_link", "trunk_link", "primary_link",
    "secondary_link", "tertiary_link",
}
TUNNEL_YES = {"yes", "building_passage", "avalanche_protector"}
TOLERANCE_M = 3.0


def is_car_tunnel(tags):
    hw = tags.get("highway")
    if hw not in CAR:
        return False
    if tags.get("area") == "yes":
        return False
    if tags.get("access") in ("no", "private") or tags.get("motor_vehicle") == "no":
        return False
    tunnel = tags.get("tunnel")
    if tunnel not in TUNNEL_YES:
        return False
    # Железнодорожные и метро-тоннели иногда имеют highway=service внутри депо — отсекаем по railway.
    if tags.get("railway") or tags.get("subway") == "yes":
        return False
    return True


def inside(lat, lon):
    return LAT[0] <= lat <= LAT[1] and LON[0] <= lon <= LON[1]


def simplify(pts):
    """Дуглас — Пёкер; концы сохраняются."""
    keep = {0, len(pts) - 1}

    def rec(a, b):
        if b <= a + 1:
            return
        la, lo = pts[a][0], pts[a][1]
        k = math.cos(math.radians(la)) * 111320.0
        bx, by = (pts[b][1] - lo) * k, (pts[b][0] - la) * 111320.0
        length = math.hypot(bx, by) or 1e-9
        best, bi = -1.0, -1
        for i in range(a + 1, b):
            px, py = (pts[i][1] - lo) * k, (pts[i][0] - la) * 111320.0
            d = abs(bx * (0.0 - py) - (0.0 - px) * by) / length
            if d > best:
                best, bi = d, i
        if best > TOLERANCE_M:
            keep.add(bi)
            rec(a, bi)
            rec(bi, b)

    rec(0, len(pts) - 1)
    return [pts[i] for i in sorted(keep)]


class Builder(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.tunnels = []

    def way(self, w):
        if not is_car_tunnel(w.tags):
            return
        try:
            pts = [(n.location.lat, n.location.lon) for n in w.nodes]
        except osmium.InvalidLocationError:
            return
        if len(pts) < 2 or not any(inside(p[0], p[1]) for p in pts):
            return
        line = simplify(pts)
        if len(line) >= 2:
            self.tunnels.append(line)


def main(src, dst):
    b = Builder()
    b.apply_file(src, locations=True, idx="sparse_file_array," + dst + ".nodes.idx")
    out = io.BytesIO()
    out.write(b"BKTN" + struct.pack(">ii", 1, len(b.tunnels)))
    points = 0
    for line in b.tunnels:
        out.write(struct.pack(">i", len(line)))
        for lat, lon in line:
            out.write(struct.pack(">ii", round(lat * 1e6), round(lon * 1e6)))
            points += 1
    with gzip.open(dst, "wb", compresslevel=9) as g:
        g.write(out.getvalue())
    print(f"тоннелей: {len(b.tunnels)}; точек: {points}")


if __name__ == "__main__":
    args = sys.argv[1:]
    if "--bbox" in args:
        i = args.index("--bbox")
        s, w, n, e = (float(x) for x in args[i + 1].split(","))
        LAT, LON = (s, n), (w, e)
        del args[i:i + 2]
    if len(args) != 2:
        sys.exit("использование: build_tunnels.py [--bbox Ю,З,С,В] вход.osm.pbf выход.bin.gz")
    main(args[0], args[1])
