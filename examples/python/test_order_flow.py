"""Example tests for a Python trading system, run against `limitforge serve`.

    java -jar target/limitforge.jar serve &
    python3 -m unittest examples/python/test_order_flow.py
"""
import os
import unittest

from limitforge_client import Control, FixSession

FIX_PORT = int(os.environ.get("LIMITFORGE_FIX_PORT", "9876"))
HTTP = os.environ.get("LIMITFORGE_HTTP", "http://127.0.0.1:8080")


class OrderFlowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.venue = Control(HTTP)
        cls.venue.wait_until_up()

    def setUp(self):
        self.venue.reset()
        self.venue.clock("09:31:00")
        self.fix = FixSession("PY-ALGO", port=FIX_PORT)

    def tearDown(self):
        self.fix.close()

    def test_partial_fill_then_cancel(self):
        self.venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 60, "price": "100.10"}})

        self.fix.buy("B1", "DEMO", 100, "100.10")
        ack = self.fix.receive()
        self.assertEqual((ack[35], ack[150], ack[39]), ("8", "0", "0"))
        fill = self.fix.receive()
        self.assertEqual((fill[150], fill[39], fill[32], fill[31], fill[151]), ("F", "1", "60", "100.10", "40"))

        self.fix.cancel("B1", "B1-c", "DEMO")
        cancelled = self.fix.receive()
        self.assertEqual((cancelled[150], cancelled[39], cancelled[41]), ("4", "4", "B1"))

        self.venue.expect(orders={"PY-ALGO/B1": {"status": "CANCELLED", "cum": 60}},
                          positions={"PY-ALGO": {"DEMO": 60}})

    def test_replace_and_reject_paths(self):
        self.fix.buy("B1", "DEMO", 100, "99.00")
        self.assertEqual(self.fix.receive()[150], "0")
        self.fix.replace("B1", "B2", "DEMO", 50, "99.00")
        replaced = self.fix.receive()
        self.assertEqual((replaced[150], replaced[11], replaced[41], replaced[38]), ("5", "B2", "B1", "50"))

        self.fix.buy("B3", "DEMO", 10, "150.00")  # outside the ±10% collar
        rejected = self.fix.receive()
        self.assertEqual(rejected[150], "8")
        self.assertIn("PRICE_OUTSIDE_COLLAR", rejected[58])

        self.fix.cancel("NOPE", "X1", "DEMO")
        self.assertEqual(self.fix.receive()[35], "9")

    def test_a_busted_trade_corrects_the_position(self):
        """A trading system's own position keeping must undo a fill the venue busts later."""
        self.venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 100, "price": "100.10"}})
        position = 0
        fills = {}                                   # ExecID → signed quantity, so a bust can be undone
        self.fix.buy("B1", "DEMO", 30, "100.10")
        self.fix.buy("B2", "DEMO", 20, "100.10")
        for _ in range(4):                           # two acks, two fills
            report = self.fix.receive()
            if report[150] == "F":
                fills[report[17]] = int(report[32])
                position += int(report[32])
        self.assertEqual(position, 50)

        trade = next(iter(fills))                   # the first fill's ExecID, "T<trade>-B"
        self.venue.steps({"bust": int(trade[1:trade.index("-")])})
        cancel = self.fix.receive()
        self.assertEqual((cancel[150], cancel[19], cancel[14], cancel[151]), ("H", trade, "0", "0"))
        position -= fills.pop(cancel[19])            # ExecRefID names the fill to undo
        self.assertEqual(position, 20)
        self.venue.expect(positions={"PY-ALGO": {"DEMO": 20}})

    def test_a_resent_report_is_recognised_by_exec_id(self):
        """After a failover a venue may send a report again (PossResend=Y): count each ExecID once."""
        self.venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 40, "price": "100.10"}})
        self.venue.faults("PY-ALGO", duplicateNext=2)
        self.fix.buy("B1", "DEMO", 40, "100.10")
        seen, position = set(), 0
        reports = [self.fix.receive() for _ in range(4)]   # ack, ack again, fill, fill again
        for report in reports:
            if report[17] in seen:
                self.assertEqual(report.get(97), "Y", "only a resend may repeat an ExecID")
                continue
            seen.add(report[17])
            if report[150] == "F":
                position += int(report[32])
        self.assertEqual(position, 40)
        self.assertEqual([r[150] for r in reports], ["0", "0", "F", "F"])

    def test_a_lost_ack_is_recovered_with_a_status_request(self):
        self.venue.faults("PY-ALGO", dropNext=1)
        self.fix.buy("B1", "DEMO", 10, "99.00")
        with self.assertRaises(TimeoutError):
            self.fix.receive(timeout=0.5)  # the ack never comes

        self.fix.status("B1", "DEMO", request_id="where-is-B1")
        status = self.fix.receive()
        self.assertEqual((status[150], status[39], status[790]), ("I", "0", "where-is-B1"))

        self.fix.buy("B2", "DEMO", 10, "98.00")
        self.assertEqual(self.fix.receive()[11], "B2")
        self.fix.mass_cancel("MC1", "DEMO")
        cancelled = {self.fix.receive()[11], self.fix.receive()[11]}
        self.assertEqual(cancelled, {"B1", "B2"})
        report = self.fix.receive()
        self.assertEqual((report[35], report[531], report[533]), ("r", "1", "2"))

    def test_reconcile_after_a_dropped_connection(self):
        self.fix.buy("B1", "DEMO", 10, "99.00")
        self.fix.buy("B2", "DEMO", 10, "98.00")
        self.fix.receive(), self.fix.receive()
        self.assertEqual(set(self.fix.working_orders("before")), {"B1", "B2"})

        self.venue.faults("PY-ALGO", disconnect=True)
        with self.assertRaises((ConnectionError, OSError)):
            self.fix.receive(timeout=2)
        self.fix.sock.close()
        self.fix = FixSession("PY-ALGO", port=FIX_PORT)
        # Cancel-on-disconnect: nothing is working, though no cancel report ever reached us.
        self.assertEqual(self.fix.working_orders("after"), {})
        self.fix.status("B1", "DEMO")
        self.assertEqual(self.fix.receive()[39], "4")

    def test_reference_data_comes_from_the_venue(self):
        """Load lot and tick sizes at startup instead of hard-coding them."""
        instruments = self.fix.instruments("REF1")
        self.assertEqual(instruments["DEMO"]["lot"], 1)
        self.assertEqual(instruments["DEMO"]["tick"], "0.01")
        self.assertEqual(set(instruments["DEMO"]), {"lot", "tick", "currency"})

    def test_pending_states_come_before_the_answer(self):
        """A venue that acknowledges receipt first: Pending New, then New; Pending Cancel, then Cancelled."""
        self.venue.faults("PY-ALGO", pendingStates=True)
        try:
            self.fix.buy("B1", "DEMO", 10, "99.00")
            self.assertEqual([self.fix.receive()[150] for _ in range(2)], ["A", "0"])
            self.fix.cancel("B1", "C1", "DEMO")
            pending, cancelled = self.fix.receive(), self.fix.receive()
            self.assertEqual((pending[150], pending[39], pending[11], pending[41]), ("6", "6", "C1", "B1"))
            self.assertEqual(cancelled[150], "4")
        finally:
            self.venue.faults("PY-ALGO", pendingStates=False)

    def test_a_corrected_trade_reprices_the_fill(self):
        """A trade correction changes the fill's price, not the quantity: re-price, don't add a fill."""
        self.venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.10"}})
        self.fix.buy("B1", "DEMO", 10, "100.10")
        self.fix.receive()
        fill = self.fix.receive()
        trade = int(fill[527][1:])
        self.venue.steps({"correct": {"trade": trade, "price": "100.05"}})
        corrected = self.fix.receive()
        self.assertEqual((corrected[150], corrected[19], corrected[31], corrected[14]), ("G", fill[17], "100.05", "10"))
        self.assertEqual(float(corrected[6]), 100.05)

    def test_a_post_only_order_never_takes_liquidity(self):
        """A post-only order that would trade is rejected; one behind the touch rests, then leaves at a halt."""
        self.venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.10"}})
        self.fix.buy("P1", "DEMO", 10, "100.10", post_only=True)
        rejected = self.fix.receive()
        self.assertEqual(rejected[150], "8")
        self.assertTrue(rejected[58].startswith("WOULD_TAKE_LIQUIDITY"), rejected[58])
        self.fix.buy("P2", "DEMO", 10, "100.09", post_only=True)
        ack = self.fix.receive()
        self.assertEqual((ack[150], ack[18]), ("0", "6"))
        self.venue.steps({"halt": "DEMO"})
        cancelled = self.fix.receive()
        self.assertEqual((cancelled[150], cancelled[58]), ("4", "POST_ONLY_CALL_PHASE"))

    def test_a_short_sale_is_repriced_above_the_bid(self):
        """Under the price test a short sale at the bid is restated one tick above it: track the new price."""
        self.venue.steps({"restrictShortSales": "DEMO"},
                         {"buy": {"id": "B1", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.00"}})
        self.fix.sell("S1", "DEMO", 10, "100.00", short="short")
        ack = self.fix.receive()
        self.assertEqual((ack[150], ack[54]), ("0", "5"))
        restated = self.fix.receive()
        self.assertEqual((restated[150], restated[378], restated[44], restated[54]), ("D", "3", "100.01", "5"))
        self.venue.expect(orders={"PY-ALGO/S1": {"status": "NEW", "price": "100.01", "shortSale": "SHORT"}})

    def test_a_midpoint_peg_follows_the_midpoint(self):
        """A midpoint peg is restated each time the midpoint moves: track PeggedPrice (839), not Price."""
        self.venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.10"}},
                         {"buy": {"id": "B1", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.00"}})
        self.fix.midpoint_peg("M1", "DEMO", "1", 10)
        ack = self.fix.receive()
        self.assertEqual((ack[150], ack[40], ack[18], ack[839]), ("0", "P", "M", "100.05"))
        self.venue.steps({"buy": {"id": "B2", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.01"}})
        restated = self.fix.receive()
        self.assertEqual((restated[150], restated[378], restated[839]), ("D", "3", "100.055"))
        self.venue.steps({"sell": {"id": "S2", "by": "MM", "symbol": "DEMO", "qty": 4}})
        fill = self.fix.receive()
        self.assertEqual((fill[150], fill[31], fill[32]), ("F", "100.055", "4"))

    def test_a_hidden_order_is_filled_but_never_displayed(self):
        """A non-displayed order (ExecInst N) is not in the book data, yet incoming orders reach it."""
        self.venue.steps({"buy": {"id": "B1", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.00"}})
        self.fix.buy("H1", "DEMO", 10, "100.05", hidden=True)
        ack = self.fix.receive()
        self.assertEqual((ack[150], ack[18]), ("0", "N"))
        self.venue.expect(book={"DEMO": {"bids": [["100.00", 10]]}})
        self.venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 4, "price": "100.00"}})
        fill = self.fix.receive()
        self.assertEqual((fill[150], fill[31], fill[32]), ("F", "100.05", "4"))

    def test_the_session_status_drives_end_of_day(self):
        """Pre-close and closed come from the venue, with today's close time: no hard-coded clock."""
        status = self.fix.subscribe_session("S1")
        self.assertEqual((status[336], status[340]), ("1", "2"))
        self.assertTrue(status[344].endswith("16:05:00.000"), status[344])
        self.venue.clock("16:00:01")
        self.assertEqual(self.fix.receive()[340], "5")

    def test_a_failed_expectation_explains_the_order(self):
        self.fix.buy("B1", "DEMO", 10, "99.00")
        self.fix.receive()
        with self.assertRaises(AssertionError) as failure:
            self.venue.expect(orders={"PY-ALGO/B1": "FILLED"})
        self.assertIn("expected FILLED, got NEW", str(failure.exception))
        self.assertIn("needs: a seller at 99.00 or lower", str(failure.exception))


if __name__ == "__main__":
    unittest.main()
