"""Build the offline KCA park layer from the three original 2024-08-01 CSVs."""

import csv
from decimal import Decimal
import hashlib
from pathlib import Path
import sys


SOURCES = {
    "15133028": ("국립공원", "4c6152dcb3b79d46b8838d9337b43ba96b5c33dbe7eb16740511943d34ba21a2"),
    "15133036": ("도립공원", "d1a15032d39f349837407b648a36ffd03a613af4ea55b7a4d5bb0e59babbaed1"),
    "15133040": ("군립공원", "62b841a16467faded166e6244ddc83282c2bd5f415d5e63dea53e10d98d38af6"),
}


def prepare(folder: Path) -> bytes:
    sites = {}
    count = 0
    for number, (kind, digest) in SOURCES.items():
        raw = (folder / f"{number}.csv").read_bytes()
        if hashlib.sha256(raw).hexdigest() != digest:
            raise ValueError(f"{number} differs from the reviewed snapshot")
        rows = csv.reader(raw.decode("cp949").splitlines())
        if next(rows) != ["공원명", "용도", "주소", "경도", "위도"]:
            raise ValueError("Unexpected columns")
        for park, service, _, lon, lat in rows:
            if service not in ("4G", "5G"):
                continue
            if not (32 <= Decimal(lat) <= 39 and 124 <= Decimal(lon) <= 132):
                raise ValueError("Outside the expected extent")
            point = (round(Decimal(lat) * 10**6), round(Decimal(lon) * 10**6))
            name = park.strip() + kind
            previous, flags = sites.get(point, (name, 0))
            if name != previous or not park.strip() or "\t" in park:
                raise ValueError("Inconsistent park")
            sites[point] = name, flags | (1 if service == "4G" else 2)
            count += 1
    if (count, len(sites)) != (11066, 4797):
        raise ValueError("Unexpected station counts")
    return "".join(f"{lat}\t{lon}\t{mask}\t{name}\n" for (lat, lon), (name, mask)
                   in sorted(sites.items())).encode("utf-8")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("python tools/prepare_kca.py <folder with the 3 numbered CSVs>")
    asset = Path(__file__).resolve().parents[1] / "app/src/main/assets/kca-20240801.tsv"
    result = prepare(Path(sys.argv[1]))
    asset.write_bytes(result)
    print(f"{len(result.splitlines())} coordinates, SHA-256 {hashlib.sha256(result).hexdigest()}")
