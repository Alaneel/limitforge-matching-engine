"""Check the README download path and its standalone workbench, or rebuild the ZIP."""
import argparse
import re
from html.parser import HTMLParser
from io import BytesIO
from pathlib import Path
from xml.etree.ElementTree import Element, SubElement
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
HTML = ROOT / "target/auction-wasm/index.html"
ARCHIVE = HERE / "auction-workbench.zip"


def check_download(readme, target, name):
    # Both guides use inline Markdown links. Don't count an example command
    # (or a late link below it) as the reader's first-run download route.
    readme = re.sub(r"<!--.*?-->", "", readme, flags=re.S)
    intro = re.split(r"(?m)^ {0,3}(?:`{3,}|~{3,})", readme, maxsplit=1)[0]
    intro = re.sub(r"(`+).*?\1", "", intro, flags=re.S)
    if not re.search(r"(?<!!)\[[^\]\n]+\]\(" + re.escape(target) + r"\)", intro):
        raise SystemExit(f"{name}: missing direct ZIP link before the first code block: {target}")


class Controls(HTMLParser):
    """Small semantic projection of our HTML, not a browser or a second matcher."""
    tags = {"label", "select", "option", "textarea", "button", "details", "table", "th", "tbody",
            "script", "style", "template"}

    def __init__(self):
        super().__init__()
        self.root = Element("root")
        self.stack = [self.root]

    def handle_starttag(self, tag, attrs):
        if tag in {"script", "style", "template"}:
            self.stack.append(Element(tag))  # Inert markup is not a visible control.
        elif tag in self.tags:
            self.stack.append(SubElement(self.stack[-1], tag, dict(attrs)))

    def handle_endtag(self, tag):
        if tag in self.tags and self.stack[-1].tag == tag:
            self.stack.pop()

    def handle_data(self, data):
        node = self.stack[-1]
        if node.tag in {"label", "option", "button", "th"}:
            node.text = (node.text or "") + data


def check_controls(html):
    ui = Controls()
    ui.feed(html.decode("utf-8"))
    ui.close()
    text = lambda node: " ".join((node.text or "").split())
    def labeled(tag, control_id, name):
        control = ui.root.find(f".//{tag}[@id='{control_id}']")
        if control is None or not any(text(label) == name and
                                      (label.get("for") == control_id or control in label.iter(tag))
                                      for label in ui.root.iter("label")):
            raise SystemExit(f"Workbench is missing the {name} control")
        return control

    select = labeled("select", "scenario", "Starting point")
    labeled("textarea", "orders", "Limit orders")
    options = {(opt.get("value"), text(opt)) for opt in select.iter("option") if "disabled" not in opt.attrib}
    if not {("sell-third", "Sell arrives third"), ("buy-third", "Buy arrives third")} <= options:
        raise SystemExit("Starting point is missing an arrival-path preset")
    if not any(text(btn) == "Clear auction" for btn in ui.root.findall(".//button[@id='run']")):
        raise SystemExit("Workbench is missing the Clear auction button")
    tables = ui.root.findall(".//details[@id='indications-panel']//table")
    needed = {"Step", "Added order", "Indicative price", "Can pair", "Excess"}
    if not any(table.find(".//tbody[@id='indication-rows']") is not None and
               needed <= {text(th) for th in table.iter("th")} for table in tables):
        raise SystemExit("Indications table is missing a walkthrough column or its result rows")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--refresh", action="store_true", help="replace the tracked demo after rebuilding it")
    args = parser.parse_args()
    html = HTML.read_bytes()
    for guide in [ROOT / "README.md", HERE / "README.md"]:
        target = ARCHIVE.relative_to(guide.parent).as_posix() + "?raw=true"
        check_download(guide.read_text(encoding="utf-8"), target, guide.relative_to(ROOT))
    if args.refresh:
        data = BytesIO()
        with ZipFile(data, "w") as bundle:
            entry = ZipInfo("index.html", (1980, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            bundle.writestr(entry, html, compress_type=ZIP_DEFLATED, compresslevel=9)
    # Different zlib releases may use different compressed streams. What
    # readers execute must nevertheless equal the pinned build byte for byte.
    with ZipFile(data if args.refresh else ARCHIVE) as bundle:
        if bundle.namelist() != ["index.html"]:
            raise SystemExit("Download must contain exactly one index.html")
        document = bundle.read("index.html")
        if document != html:
            raise SystemExit("Published demo differs from the build; inspect changes, then use --refresh.")
        check_controls(document)
    if args.refresh:  # Don't overwrite the distributed file if a check above failed.
        ARCHIVE.write_bytes(data.getvalue())
    print(f"Verified both README download routes and workbench controls: {ARCHIVE.stat().st_size} bytes, one HTML document.")


if __name__ == "__main__":
    main()
