#!/usr/bin/env python3
"""Generate or verify static Auction Lab replays using the actual Java CLI.

Uses only Python's standard library. Decimal JSON tokens stay Decimal values
through parsing and serialization; they are never converted to binary floats.
"""

import argparse
from copy import deepcopy
from decimal import Decimal
import json
from pathlib import Path
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "examples/auction-lab/reference-at-close.json"
OUTPUT = ROOT / "ui/public/auction-lab/examples.json"
PRESETS = (
    ("baseline", "32.00", "32.40"),
    ("higher-open", "32.30", "32.40"),
    ("no-cross", "32.00", "31.80"),
)


def reject_constant(value):
    raise ValueError(f"Non-JSON numeric constant: {value}")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON object member: {key}")
        result[key] = value
    return result


def read_json(text, label):
    try:
        return json.loads(
            text,
            parse_float=Decimal,
            parse_int=int,
            parse_constant=reject_constant,
            object_pairs_hook=unique_object,
        )
    except (ValueError, TypeError) as error:
        raise ValueError(f"{label}: invalid JSON ({error})") from error


def exact_json(value, level=0):
    """Pretty-print exact JSON numbers without json.dumps' float conversion."""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, int):
        return str(value)
    if isinstance(value, Decimal):
        if not value.is_finite():
            raise ValueError("Non-finite decimal cannot be written as JSON")
        return str(value)
    if isinstance(value, str):
        return json.dumps(value, ensure_ascii=False)
    indent = "  " * level
    child_indent = "  " * (level + 1)
    if isinstance(value, list):
        if not value:
            return "[]"
        return "[\n" + ",\n".join(child_indent + exact_json(entry, level + 1) for entry in value) + "\n" + indent + "]"
    if isinstance(value, dict):
        if not value:
            return "{}"
        if not all(isinstance(key, str) for key in value):
            raise ValueError("JSON object keys must be strings")
        return "{\n" + ",\n".join(
            child_indent + json.dumps(key, ensure_ascii=False) + ": " + exact_json(entry, level + 1)
            for key, entry in value.items()
        ) + "\n" + indent + "}"
    raise ValueError(f"Refusing an inexact or unsupported JSON value: {type(value).__name__}")


def indexed_orders(request):
    if not isinstance(request, dict) or not isinstance(request.get("orders"), list):
        raise ValueError("The canonical request must contain an orders array")
    orders = {}
    for order in request["orders"]:
        if not isinstance(order, dict) or not isinstance(order.get("orderId"), str):
            raise ValueError("Each canonical order must have a string orderId")
        if order["orderId"] in orders:
            raise ValueError("The canonical request has duplicate order IDs")
        orders[order["orderId"]] = order
    if set(orders) != {"OS", "OB", "CS", "CB"}:
        raise ValueError("This fixture generator requires exactly the canonical OS, OB, CS, CB orders")
    for order_id, side in (("OS", "SELL"), ("OB", "BUY"), ("CS", "SELL"), ("CB", "BUY")):
        if orders[order_id].get("side") != side or orders[order_id].get("type") != "LIMIT":
            raise ValueError(f"Canonical {order_id} must remain a {side} LIMIT order")
    return orders


def scenario(request, opening, bid):
    result = deepcopy(request)
    orders = indexed_orders(result)
    orders["OS"]["price"] = Decimal(opening)
    orders["OB"]["price"] = Decimal(opening)
    orders["CB"]["price"] = Decimal(bid)
    return result


def run_engine(jar, request, preset_id, directory):
    request_file = directory / f"{preset_id}.json"
    request_file.write_text(exact_json(request) + "\n", encoding="utf-8")
    process = subprocess.run(
        ["java", "-jar", str(jar), "--explain-auctions", str(request_file)],
        cwd=ROOT,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=30,
        check=False,
    )
    if process.returncode != 0:
        raise ValueError(f"{preset_id}: Java exited {process.returncode}: {process.stderr.strip()}")
    if process.stderr.strip():
        raise ValueError(f"{preset_id}: unexpected Java diagnostic: {process.stderr.strip()}")
    report = read_json(process.stdout, f"{preset_id} engine response")
    if not isinstance(report, dict):
        raise ValueError(f"{preset_id}: the engine response must be a JSON object")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify the whole committed fixture against fresh Java runs")
    parser.add_argument("--jar", type=Path, default=ROOT / "target/limitforge-engine-1.0.0.jar", help="path to an already-built LimitForge JAR")
    args = parser.parse_args()
    jar = args.jar.resolve()
    if not jar.is_file():
        raise ValueError(f"Built JAR not found: {jar}; build it before generating replays")
    request = read_json(SOURCE.read_text(encoding="utf-8"), "canonical request")
    indexed_orders(request)
    presets = []
    with tempfile.TemporaryDirectory(prefix="limitforge-auction-lab-") as temporary:
        for preset_id, opening, bid in PRESETS:
            report = run_engine(jar, scenario(request, opening, bid), preset_id, Path(temporary))
            presets.append({"id": preset_id, "opening": opening, "bid": bid, "report": report})
    fixture = (exact_json({"request": request, "presets": presets}) + "\n").encode("utf-8")
    if args.check:
        if not OUTPUT.is_file() or OUTPUT.read_bytes() != fixture:
            raise ValueError("Auction Lab fixture differs from the canonical request or live Java output; regenerate it with python3 scripts/auction-lab-fixtures.py")
        print("Verified all 3 Auction Lab presets and the complete fixture against the Java JAR.")
    else:
        OUTPUT.parent.mkdir(parents=True, exist_ok=True)
        OUTPUT.write_bytes(fixture)
        print(f"Generated all 3 Auction Lab presets from the Java JAR: {OUTPUT.relative_to(ROOT)}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        print(f"Auction Lab fixtures: {error}", file=sys.stderr)
        sys.exit(1)
