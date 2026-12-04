"""A minimal FIX 4.4 client and HTTP helper for LimitForge, using only the Python standard library.

It is deliberately small: enough to log on, send orders, cancels, replaces, status requests and
mass cancels, and read the responses, so a Python trading system's tests can drive LimitForge without a FIX engine dependency.
"""
import json
import socket
import time
import urllib.request
from datetime import datetime, timezone

SOH = "\x01"


def _checksum(data: bytes) -> str:
    return f"{sum(data) % 256:03d}"


def encode(msg_type: str, sender: str, target: str, seq: int, fields: list) -> bytes:
    """Builds a FIX 4.4 message; fields is a list of (tag, value) pairs in order."""
    now = datetime.now(timezone.utc).strftime("%Y%m%d-%H:%M:%S.%f")[:-3]
    body = [(35, msg_type), (49, sender), (56, target), (34, seq), (52, now)] + list(fields)
    body_text = "".join(f"{tag}={value}{SOH}" for tag, value in body)
    head = f"8=FIX.4.4{SOH}9={len(body_text.encode())}{SOH}"
    message = (head + body_text).encode()
    return message + f"10={_checksum(message)}{SOH}".encode()


def decode(raw: bytes) -> dict:
    """Parses one FIX message into {tag: value}; repeated tags keep their last value. All fields in
    order are under "pairs", for repeating groups (see entries)."""
    fields = {"pairs": []}
    for part in raw.decode().split(SOH):
        if "=" in part:
            tag, value = part.split("=", 1)
            fields[int(tag)] = value
            fields["pairs"].append((int(tag), value))
    return fields


def entries(message: dict, count_tag: int, first_tag: int, tags: set) -> list:
    """The repeating group counted by count_tag as a list of {tag: value}. Each entry starts with
    first_tag, the group's first field; tags are the fields the group may hold, and the first
    other field ends it. Nested groups are not supported."""
    groups, inside = [], False
    for tag, value in message["pairs"]:
        if tag == count_tag:
            inside = True
            continue
        if not inside:
            continue
        if tag != first_tag and tag not in tags:
            break
        if tag == first_tag:
            groups.append({})
        if groups:
            groups[-1][tag] = value
    if len(groups) != int(message.get(count_tag, "0")):
        raise ValueError(f"group {count_tag}: expected {message.get(count_tag)} entries, found {len(groups)}")
    return groups


class FixSession:
    """One FIX 4.4 initiator session. The SenderCompID is the LimitForge participant id."""

    def __init__(self, participant: str, host: str = "127.0.0.1", port: int = 9876, target: str = "LIMITFORGE"):
        self.participant, self.target = participant, target
        self.seq = 1
        self.buffer = b""
        self.sock = socket.create_connection((host, port), timeout=5)
        self.send("A", [(98, 0), (108, 30), (141, "Y")])
        logon = self.receive()
        if logon.get(35) != "A":
            raise RuntimeError(f"logon refused: {logon}")

    def send(self, msg_type: str, fields: list) -> None:
        self.sock.sendall(encode(msg_type, self.participant, self.target, self.seq, fields))
        self.seq += 1

    def receive(self, timeout: float = 5.0) -> dict:
        """The next application or session message, skipping heartbeats."""
        deadline = time.monotonic() + timeout
        while True:
            end = self.buffer.find(SOH.encode() + b"10=")
            if end >= 0:
                stop = self.buffer.find(SOH.encode(), end + 1)
                if stop >= 0:
                    raw, self.buffer = self.buffer[:stop + 1], self.buffer[stop + 1:]
                    message = decode(raw)
                    if message.get(35) == "0":
                        continue
                    if message.get(35) == "1":  # test request: answer it
                        self.send("0", [(112, message.get(112, ""))])
                        continue
                    return message
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("no FIX message")
            self.sock.settimeout(remaining)
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("venue closed the connection")
            self.buffer += chunk

    def buy(self, cl_ord_id, symbol, qty, price=None, tif="0", post_only=False, hidden=False):
        """hidden: a non-displayed limit order (ExecInst N)."""
        self._order(cl_ord_id, symbol, "1", qty, price, tif, post_only, hidden=hidden)

    def sell(self, cl_ord_id, symbol, qty, price=None, tif="0", post_only=False, short=None):
        """short: None for a long sale, "short" (Side 5) or "exempt" (Side 6)."""
        side = {None: "2", "short": "5", "exempt": "6"}[short]
        self._order(cl_ord_id, symbol, side, qty, price, tif, post_only)

    def midpoint_peg(self, cl_ord_id, symbol, side, qty, limit=None, tif="0"):
        """Hidden order pegged to the midpoint of the best bid and offer; side "1" buy or "2" sell."""
        self._order(cl_ord_id, symbol, side, qty, limit, tif, peg=True)

    def _order(self, cl_ord_id, symbol, side, qty, price, tif, post_only=False, peg=False, hidden=False):
        order_type = "P" if peg else "2" if price else "1"
        fields = [(11, cl_ord_id), (55, symbol), (54, side), (60, _now()), (38, qty), (40, order_type)]
        if price:
            fields.append((44, price))  # for a peg: its limit
        fields.append((59, tif))
        # ExecInst: 6 participate don't initiate, M mid-price peg, N non-displayed
        exec_inst = [value for value, wanted in (("6", post_only), ("M", peg), ("N", hidden)) if wanted]
        if exec_inst:
            fields.append((18, " ".join(exec_inst)))
        self.send("D", fields)

    def cancel(self, orig_cl_ord_id, cl_ord_id, symbol, side="1"):
        self.send("F", [(41, orig_cl_ord_id), (11, cl_ord_id), (55, symbol), (54, side), (60, _now())])

    def replace(self, orig_cl_ord_id, cl_ord_id, symbol, qty, price, side="1"):
        self.send("G", [(41, orig_cl_ord_id), (11, cl_ord_id), (55, symbol), (54, side), (60, _now()),
                        (38, qty), (40, "2"), (44, price)])

    def status(self, cl_ord_id, symbol, side="1", request_id=None):
        """OrderStatusRequest: the answer is an ExecutionReport with ExecType I."""
        fields = [(11, cl_ord_id)]
        if request_id:
            fields.append((790, request_id))
        self.send("H", fields + [(55, symbol), (54, side)])

    def mass_status(self, request_id, symbol=None):
        """OrderMassStatusRequest: one ExecutionReport (ExecType I) per working order, TotNumReports
        (911) on each and LastRptRequested (912) Y on the last."""
        fields = [(584, request_id), (585, "1" if symbol else "7")]
        if symbol:
            fields.append((55, symbol))
        self.send("AF", fields)

    def working_orders(self, request_id, symbol=None):
        """Asks for the working orders and collects the answer: {ClOrdID: report}."""
        self.mass_status(request_id, symbol)
        orders = {}
        while True:
            report = self.receive()
            if report.get(35) != "8" or report.get(584) != request_id:
                raise RuntimeError(f"unexpected message while collecting mass status: {report}")
            if report[911] != "0":
                orders[report[11]] = report
            if report[912] == "Y":
                return orders

    def instruments(self, request_id):
        """SecurityListRequest for every instrument: {symbol: {"lot": RoundLot, "tick": tick, ...}}."""
        self.send("x", [(320, request_id), (559, "4")])
        answer = self.receive()
        if answer.get(35) != "y" or answer.get(560) != "0":
            raise RuntimeError(f"security list refused: {answer}")
        return {entry[55]: {"lot": int(entry[561]), "tick": entry[58].removeprefix("tick "), "currency": entry.get(15)}
                for entry in entries(answer, 146, 55, {15, 561, 562, 58})}

    def subscribe_session(self, request_id):
        """TradingSessionStatusRequest, subscribing: returns the current TradingSessionStatus (h)."""
        self.send("g", [(335, request_id), (263, "1")])
        answer = self.receive()
        if answer.get(35) != "h":
            raise RuntimeError(f"no trading session status: {answer}")
        return answer

    def mass_cancel(self, cl_ord_id, symbol=None):
        """OrderMassCancelRequest for one instrument, or for all orders if symbol is None."""
        fields = [(11, cl_ord_id), (530, "1" if symbol else "7")]
        if symbol:
            fields.append((55, symbol))
        self.send("q", fields + [(60, _now())])

    def close(self):
        try:
            self.send("5", [])
            self.receive(timeout=2)
        except (OSError, TimeoutError, ConnectionError):
            pass
        self.sock.close()


def _now():
    return datetime.now(timezone.utc).strftime("%Y%m%d-%H:%M:%S.%f")[:-3]


class Control:
    """The HTTP control API: steps in scenario syntax, the clock, state, and the journal."""

    def __init__(self, base: str = "http://127.0.0.1:8080"):
        self.base = base

    def _call(self, method, path, body=None):
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(self.base + path, data=data, method=method,
                                         headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                text = response.read().decode()
        except urllib.error.HTTPError as error:
            text = error.read().decode()
        return text if path == "/journal" else json.loads(text)

    def steps(self, *steps):
        """Runs steps; raises AssertionError listing failed expectations."""
        result = self._call("POST", "/steps", list(steps))
        if not result.get("ok"):
            problems = [result.get("error")] if result.get("error") else []
            for failure in result.get("failures", []):
                problems.append(f"{failure['path']}: {failure['message']}\n    " + "\n    ".join(failure["explanation"]))
            raise AssertionError("\n".join(problems))
        return result["events"]

    def expect(self, **expectation):
        return self.steps({"expect": expectation})

    def clock(self, to):
        return self.steps({"at": to})

    def order(self, participant, cl_ord_id):
        return self._call("GET", f"/orders/{participant}/{cl_ord_id}")

    def faults(self, participant, **faults):
        """Fault injection, e.g. faults("PY-ALGO", dropNext=1) or faults("PY-ALGO", ackDelayMs=200)."""
        return self._call("POST", "/faults", {"by": participant, **faults})

    def reset(self):
        return self._call("POST", "/reset", {})

    def journal(self):
        return self._call("GET", "/journal")

    def wait_until_up(self, seconds=30):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            try:
                if self._call("GET", "/health").get("status") == "ok":
                    return
            except OSError:
                time.sleep(0.2)
        raise TimeoutError("LimitForge did not start")
