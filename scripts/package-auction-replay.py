#!/usr/bin/env python3
"""Package the recorded Auction Lab as one offline, file://-usable HTML file."""

from decimal import Decimal
from html.parser import HTMLParser
import json
from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "ui/public/auction-lab"
OUTPUT = ROOT / "target/auction-lab-replay.html"
STYLE_MARKER = '<link rel="stylesheet" href="./style.css">'
SCRIPT_MARKER = '<script type="module" src="./lab.js"></script>'


class AssetMarkers(HTMLParser):
    """Check actual elements, so marker text in a comment cannot count."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.stylesheets = []
        self.stylesheet_positions = []
        self.external_scripts = []
        self.script_positions = []
        self.existing_replay = False

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if attributes.get("id") == "offline-replay":
            self.existing_replay = True
        if tag == "link" and "stylesheet" in (attributes.get("rel") or "").lower().split():
            self.stylesheets.append(attributes.get("href"))
            self.stylesheet_positions.append(self.getpos())
        if tag == "script" and "src" in attributes:
            self.external_scripts.append((attributes.get("type"), attributes.get("src")))
            self.script_positions.append(self.getpos())


def reject_constant(value):
    raise ValueError(f"Non-JSON numeric constant in replay data: {value}")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate replay JSON member: {key}")
        result[key] = value
    return result


def package(html, css, javascript, examples):
    for marker, label in ((STYLE_MARKER, "stylesheet"), (SCRIPT_MARKER, "module script")):
        if html.count(marker) != 1:
            raise ValueError(f"Expected exactly one unmodified {label} marker")
    markers = AssetMarkers()
    markers.feed(html)
    markers.close()
    if markers.stylesheets != ["./style.css"]:
        raise ValueError("Missing or ambiguous external stylesheet elements")
    if markers.external_scripts != [("module", "./lab.js")]:
        raise ValueError("Missing or ambiguous external module script elements")
    for position, marker in ((markers.stylesheet_positions[0], STYLE_MARKER),
                             (markers.script_positions[0], SCRIPT_MARKER)):
        line, column = position
        offset = sum(len(part) + 1 for part in html.split("\n")[:line - 1]) + column
        if not html.startswith(marker, offset):
            raise ValueError("An exact asset marker occurs outside its intended HTML element")
    if markers.existing_replay:
        raise ValueError("The source HTML already contains an offline-replay element")
    if re.search(r"</style", css, flags=re.IGNORECASE):
        raise ValueError("CSS contains an unsafe closing style tag")
    if re.search(r"</script", javascript, flags=re.IGNORECASE):
        raise ValueError("JavaScript contains an unsafe closing script tag")
    # An unchanged module containing HTML comment openers can put the HTML
    # parser into an escaped script state. Reject that ambiguity instead of
    # rewriting JavaScript source when embedding it.
    if "<!--" in javascript:
        raise ValueError("JavaScript contains an unsafe HTML comment opener")
    corpus = json.loads(
        examples,
        parse_float=Decimal,
        parse_constant=reject_constant,
        object_pairs_hook=unique_object,
    )
    if not isinstance(corpus, dict) or not isinstance(corpus.get("request"), dict) \
            or not isinstance(corpus.get("presets"), list) or not corpus["presets"]:
        raise ValueError("Replay data must contain a request object and a non-empty presets array")
    # Preserve every JSON number token verbatim. Escaping literal '<' prevents
    # data strings from terminating this application/json script element.
    embedded_examples = examples.replace("<", "\\u003c")
    style = "<style>\n" + css + "\n</style>"
    scripts = '<script type="application/json" id="offline-replay">\n' + embedded_examples \
        + '\n</script>\n<script type="module">\n' + javascript + "\n</script>"
    return html.replace(STYLE_MARKER, style).replace(SCRIPT_MARKER, scripts)


def read_utf8(path):
    # Decode bytes directly to keep source JavaScript line endings unchanged.
    return path.read_bytes().decode("utf-8")


def main():
    result = package(
        read_utf8(ASSETS / "index.html"),
        read_utf8(ASSETS / "style.css"),
        read_utf8(ASSETS / "lab.js"),
        read_utf8(ASSETS / "examples.json"),
    )
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_bytes(result.encode("utf-8"))
    print(f"Packaged standalone Auction Lab replay: {OUTPUT.relative_to(ROOT)} ({OUTPUT.stat().st_size:,} bytes)")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as error:
        print(f"Auction Lab replay: {error}", file=sys.stderr)
        sys.exit(1)
