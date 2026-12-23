"""Build the Android MCC 450 lookup asset from verified public snapshots.

Run from the repository root. No device data, personal API keys or contacts are used.
Source and attribution details are in THIRD_PARTY_NOTICES.md.
"""
import argparse
from collections import Counter
import csv
from decimal import Decimal
import gzip
from hashlib import sha256
import datetime
import io
from pathlib import Path
import struct
import urllib.request

MONTHS = {
    "2026-12": "7ba9ee205f13511e1cb0b7bd997b770a0e085726ea398037d546c15e706b6e7d",
    "2026-11": "2ad9ed295e6be12a24c3f160a62a60acc2d4e764daf8fea1634951afcbc7d9c4",
    "2026-10": "d55b54b5d76a1a2caa4f0e737e1d55c4694dc82416f39d9255c7f6ce711c07cb",
}
MIRROR = "https://github.com/NorthveilSystems/treadstone-celldata/releases/download/{month}/450.csv.gz"
TARGET = Path("app/src/main/assets/kr-cells.bin")
RECORD = struct.Struct(">qiiiHh")
# Both original archives are public worldwide exports. Keep only Korean LTE/NR records in memory.
# A locally cached subset must match the digest of those same rows, joined with LF.
ARCHIVES = [
    ("ocid-old-450.csv", "cell_towers.csv/cell_towers.csv.gz",
     "32d7b8640a0ae65a887cf8b507b4ea508be2c432b7b403913900251d8fe01186",
     "d6c8ef13e1845116ed8061f51e075a66713fb068fdb33237698c681e3d1f6d3a", 1),
    ("mls-450.csv", "MLS_Full_Cell_Export_Final/MLS-full-cell-export-final.csv.gz",
     "7a363edc7792d3f0c13c57d5a51838a5d9d508430ecb042c5374790e6afac8c5",
     "b25f32923c6657b77e2b503c41fa60bf50b97b2a695f857332c91e9f194d59a0", -1),
]


def archived(directory, name, remote, checksum, subset):
    if directory:
        data = (directory / name).read_bytes()
    else:
        import zlib
        digest = sha256()
        stream = zlib.decompressobj(31)
        out = io.BytesIO()
        tail = b""
        with urllib.request.urlopen("https://archive.org/download/" + remote, timeout=120) as response:
            while chunk := response.read(512 * 1024):
                digest.update(chunk)
                lines, _, tail = (tail + stream.decompress(chunk)).rpartition(b"\n")
                if b",450," in lines:
                    for line in lines.splitlines():
                        if line.startswith((b"LTE,450,", b"NR,450,")):
                            out.write(line + b"\n")
        if digest.hexdigest() != checksum or not stream.eof or tail.strip():
            raise ValueError("Unknown snapshot: " + name)
        data = out.getvalue()
    if sha256(data).hexdigest() != subset:
        raise ValueError("Korean subset mismatch: " + name)
    return io.TextIOWrapper(io.BytesIO(data), encoding="ascii")


def rows(file, source):
    for row in csv.reader(file):
        if len(row) != 14 or row[0] not in ("LTE", "NR") or row[1] != "450":
            continue
        nr = row[0] == "NR"
        mnc, tac, cell = map(int, row[2:5])
        if not (mnc in (5, 6, 8, 10) and 0 < tac < (1 << (24 if nr else 16)) - 1 and
                0 < cell < (1 << (36 if nr else 28))):
            continue
        lon, lat = (round(Decimal(v) * 1_000_000) for v in row[6:8])
        if not (32_000_000 <= lat <= 39_000_000 and 124_000_000 <= lon <= 132_000_000):
            continue
        samples = int(row[9])
        if samples < 1 or samples >= 2**31:
            continue
        # MCC and MNC width are fixed to 450 and two digits. Source sign distinguishes MLS.
        key = ((mnc + (1000 if nr else 0)) << 36) | cell
        updated = int(row[12]) // 86400
        if 0 < updated < 32768:
            yield key, tac, lat, lon, min(65535, samples), source * updated


def prepare():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--source", type=Path, help="Directory with YYYY-MM.gz archives and verified Korean subsets")
    ap.add_argument("--target", type=Path, default=TARGET)
    args = ap.parse_args()
    chosen = {}
    for month, expected in MONTHS.items():
        if args.source:
            raw = (args.source / (month + ".gz")).read_bytes()
        else:
            with urllib.request.urlopen(MIRROR.format(month=month), timeout=60) as response:
                raw = response.read(2_000_000)
        if sha256(raw).hexdigest() != expected:
            raise ValueError("Unexpected archive " + month)
        with gzip.open(io.BytesIO(raw), "rt", encoding="ascii") as f:
            for record in rows(f, 1):
                chosen.setdefault(record[:2], record)

    for name, remote, checksum, subset, sign in ARCHIVES:
        with archived(args.source, name, remote, checksum, subset) as f:
            for record in rows(f, sign):
                old = chosen.get(record[:2])
                if not old or (abs(record[5]), record[4]) > (abs(old[5]), old[4]):
                    chosen[record[:2]] = record
    result = bytearray()
    for key in sorted(chosen):
        result.extend(RECORD.pack(*chosen[key]))
    if not result:
        raise ValueError("empty result")
    print(Counter((r[0] >> 36, "MLS" if r[5] < 0 else "OpenCellID") for r in chosen.values()))
    print("Last observed by year", sorted(Counter(
        datetime.date.fromordinal(abs(r[5]) + 719163).year for r in chosen.values()).items()))
    print(len(chosen), len(result), sha256(result).hexdigest())
    args.target.write_bytes(result)


if __name__ == "__main__":
    prepare()
