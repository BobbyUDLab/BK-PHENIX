#!/usr/bin/env python3
"""Оценка размеров карт, дорог и рельефа для европейской России до Урала.

Считает сетку рельефа тем же шагом, что tools/dem/build_dem.py, и масштабирует
известный дорожный граф Москвы. Если рядом лежат готовые PMTiles, печатает их размер.

  python3 tools/map/estimate_sizes.py
  python3 tools/map/estimate_sizes.py --pmtiles overview-z12.pmtiles
"""
from __future__ import annotations

import argparse
import math
import os

OVERVIEW = (41.15, 19.60, 70.00, 61.50)  # юг, запад, север, восток
REGIONS = [
    ("kaliningrad", (54.28, 19.60, 55.35, 22.95)),
    ("northwest", (57.80, 27.20, 61.40, 35.80)),
    ("kola", (61.20, 28.00, 70.00, 42.20)),
    ("arkhangelsk", (61.20, 42.00, 68.20, 52.20)),
    ("center-west", (52.40, 30.40, 57.20, 35.20)),
    ("moscow", (54.20, 35.10, 57.00, 40.30)),
    ("center-east", (53.40, 40.20, 58.60, 45.20)),
    ("center-south", (50.40, 34.00, 54.30, 42.60)),
    ("volga-north", (55.40, 45.00, 61.40, 52.60)),
    ("volga-south", (50.40, 42.40, 55.50, 52.60)),
    ("crimea", (44.30, 32.40, 46.30, 36.70)),
    ("south", (43.40, 36.50, 50.50, 44.60)),
    ("caucasus", (41.15, 39.80, 45.20, 48.80)),
    ("ural-north", (56.40, 52.40, 62.00, 61.50)),
    ("ural-south", (50.40, 52.40, 56.50, 61.50)),
]
DLAT, DLON = 1 / 1200, 1 / 800
MOSCOW_DEM = (54.2, 35.1, 57.0, 40.3)
MOSCOW_DEM_GZ = 20 * 1024 * 1024
MOSCOW_ROADS = (55.20, 36.80, 56.25, 38.50)
MOSCOW_ROADS_GZ = 25 * 1024 * 1024


def area(b):
    s, w, n, e = b
    return (n - s) * (e - w)


def dem(b):
    s, w, n, e = b
    rows = math.ceil((n - s) / DLAT) + 1
    cols = math.ceil((e - w) / DLON) + 1
    raw = rows * cols * 2
    moscow_raw = dem_raw(MOSCOW_DEM)
    gz = int(MOSCOW_DEM_GZ * raw / moscow_raw)
    return rows, cols, raw, gz


def dem_raw(b):
    s, w, n, e = b
    rows = math.ceil((n - s) / DLAT) + 1
    cols = math.ceil((e - w) / DLON) + 1
    return rows * cols * 2


def mb(n):
    return n / (1024 * 1024)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--pmtiles", action="append", default=[])
    args = p.parse_args()
    print("рамка обзора", OVERVIEW)
    rows, cols, raw, gz = dem(OVERVIEW)
    print(f"рельеф всей рамки: {rows}×{cols}, сырой {mb(raw):.0f} МБ, gzip ≈ {mb(gz):.0f} МБ; загрузчик BKDM принимает не больше 20000 строк/столбцов")
    print(f"дороги всей рамки (масштаб от Москвы): ≈ {mb(MOSCOW_ROADS_GZ * area(OVERVIEW) / area(MOSCOW_ROADS)):.0f} МБ файла, в куче в несколько раз больше")
    print()
    print(f"{'регион':<14} {'рельеф gzip':>12} {'дороги gzip':>12} {'сетка рельефа':>16}")
    for name, bbox in REGIONS:
        r, c, _, g = dem(bbox)
        roads = MOSCOW_ROADS_GZ * area(bbox) / area(MOSCOW_ROADS)
        print(f"{name:<14} {mb(g):10.0f} МБ {mb(roads):10.0f} МБ {r:5}×{c:<5}")
    for path in args.pmtiles:
        if os.path.isfile(path):
            print(f"PMTiles {path}: {mb(os.path.getsize(path)):.1f} МБ")
        else:
            print(f"PMTiles {path}: файла нет")


if __name__ == "__main__":
    main()
