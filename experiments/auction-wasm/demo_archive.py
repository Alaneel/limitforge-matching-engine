"""Check or refresh the small, permanently downloadable GitHub demo."""
import argparse
from io import BytesIO
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

HERE = Path(__file__).resolve().parent
HTML = HERE.parents[1] / "target/auction-wasm/index.html"
ARCHIVE = HERE / "auction-workbench.zip"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--refresh", action="store_true", help="replace the tracked demo after rebuilding it")
    args = parser.parse_args()
    html = HTML.read_bytes()
    if args.refresh:
        data = BytesIO()
        with ZipFile(data, "w") as bundle:
            entry = ZipInfo("index.html", (1980, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            bundle.writestr(entry, html, compress_type=ZIP_DEFLATED, compresslevel=9)
        ARCHIVE.write_bytes(data.getvalue())
    # Different zlib releases may use different compressed streams. What
    # readers execute must nevertheless equal the pinned build byte for byte.
    with ZipFile(ARCHIVE) as bundle:
        if bundle.namelist() != ["index.html"] or bundle.read("index.html") != html:
            raise SystemExit("Published demo differs from the build; inspect changes, then use --refresh.")
    print(f"Verified downloadable archive: {ARCHIVE.stat().st_size} bytes, one HTML document.")


if __name__ == "__main__":
    main()
