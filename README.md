# LimitForge

**A deterministic exchange you can run in CI to test trading software.**

Your OMS, algo or trading bot connects to LimitForge over FIX 4.4 or 4.2, exactly as it would to a venue.
Your test drives the rest of the market from a scenario file or an HTTP API: counterparties, the
clock, auctions, halts, rejects and disconnects. Every run is reproducible down to the event
sequence number, and when something does not fill, LimitForge tells you why.

```yaml
# examples/closing-auction-imbalance.yaml (excerpt)
steps:
  - sell: {id: S1, by: MM, symbol: XYZ, qty: 300, price: "50.10"}
  - sell: {id: S2, by: MM, symbol: XYZ, qty: 200, price: "50.20"}
  - {at: "15:55:00", buy: {id: MOC1, by: FUND, symbol: XYZ, qty: 400, tif: MOC}}
  - at: "16:00:00"                       # closing call starts; MOC orders join the auction
  - expect:
      indication: {price: "50.20", paired: 400, surplus: 100, surplusSide: SELL}
  - {at: "16:02:00", sell: {id: S3, by: ARB, symbol: XYZ, qty: 300, price: "50.00", tif: LOC}}
  - at: "16:05:00"                       # closing auction
  - expect:
      auction: {auction: CLOSING, price: "50.10", volume: 400}
      orders: {MOC1: FILLED, S1: {status: EXPIRED, cum: 100}}
```

```console
$ limitforge test examples/
  PASS  examples/amend-and-priority.yaml  Cancel/replace and time priority  (5 expectations, 9.8 ms)
  PASS  examples/closing-auction-imbalance.yaml  Closing auction with market-on-close imbalance  (4 expectations, 7.2 ms)
  ...
21 passed, 0 failed
```

When an expectation fails, the report names the step, the field, and the order's whole story:

```text
  FAIL  broken.yaml  Cancel/replace and time priority
        step 13: orders.C1.status — expected NEW, got FILLED
            C1: sell 100 XYZ @ 10.00 DAY by C (venue order 3)
              10:00:00  accepted
              10:00:00  filled 70 @ 10.00 against T (resting, hit by an incoming order), leaves 30
              10:00:00  amended (C1 → C1#2) to 70 @ 10.00, kept its place in the queue (quantity only went down)
              now: FILLED, filled 70, leaves 0, avg 10
```

## Why this exists

Teams testing order-handling code today usually choose between a vendor testnet (shared, not
reproducible, no control over the other side of the book), a hand-written mock (no matching
semantics, so it accepts things a venue would reject and never produces a partial fill), or a
commercial FIX simulator. Open-source matching engines are libraries for building an exchange,
not something a client can connect to and test against.

LimitForge is built for the test, not the exchange:

| | LimitForge | Open-source engines and simulators¹ | Commercial FIX simulators² |
| --- | --- | --- | --- |
| Your system connects over FIX 4.4 or 4.2 with the full ER lifecycle (new, partial, filled, replaced, cancelled, expired, rejected, cancel-reject) | ✅ | rarely; mostly in-process APIs or REST | ✅ |
| Market data over FIX (full or incremental refresh): depth by price level or order by order, trades, auction imbalance; security status on halts and interruptions; trading session status | ✅ | rarely | ✅ |
| Scenario files with expectations, runnable in CI with JUnit output | ✅ | ✗ | separate product |
| Deterministic virtual clock; identical events on every run | ✅ | backtesters only | ✗ |
| Seeded background market (moving quotes, takers) that replays identically | ✅ | ✗ | ✗ |
| Recorded market data (LOBSTER order-by-order files) played in as the background market, a test's orders taking their place in the real queue | ✅ | backtesters only | ✗ |
| Opening, closing and re-opening auctions with indicative price and imbalance, and volatility interruptions, per Xetra T7 | ✅ | ✗ none found | varies |
| US Limit Up-Limit Down: price bands from the five-minute mean, limit states, trading pauses with collared reopening auctions | ✅ | not surveyed | not surveyed |
| US market-wide circuit breakers: Level 1, 2 and 3 halts of every instrument from an index instrument's fall, with re-opening auctions | ✅ | not surveyed | not surveyed |
| US auction cutoffs: market- and limit-on-open/close orders rejected, and their cancels refused, from NYSE's, Nasdaq's or Cboe's cutoff times | ✅ | not surveyed | not surveyed |
| US price protection: market order collars (the rest cancelled) and limit order price protection (rejects), per Nasdaq, NYSE or Cboe | ✅ | not surveyed | not surveyed |
| US odd lots and round lots: orders of any size, a quote built up to a round lot (Reg NMS tiers 100/40/10/1), pegs and the price test going by that quote, odd-lot trades counting in volume only | ✅ | not surveyed | not surveyed |
| Market maker mass quotes (FIX MassQuote and QuoteCancel): one quote per instrument and side, T7 priority rules, per-entry acknowledgements | ✅ | not surveyed | not surveyed |
| Market maker protection: quotes pulled after too much volume, too many fills or too large a percentage traded in a window, refused until a reset (9773=Y) | ✅ | not surveyed | not surveyed |
| Exchange pre-trade risk controls: order notional, daily credit limit (block and cancel on breach), duplicate orders, restricted symbols, kill switch | ✅ | not surveyed | not surveyed |
| US extended hours: pre-market and post-market sessions for orders flagged eligible (TimeInForce GTX or TradingSessionID), regular-hours orders held for the open | ✅ | not surveyed | not surveyed |
| Self-trade prevention, cancel/replace priority rules, iceberg, stop, post-only, hidden, midpoint peg and minimum-quantity orders, short sale marking and the Reg SHO price test, risk rejects, message throttles | ✅ | partial | ✅ |
| Fault injection: rejects on demand, delayed or lost acks, dropped connections, cancel-on-disconnect | ✅ | ✗ | ✅ |
| Venue-initiated trade busts (ExecType H with ExecRefID; positions and stats corrected) | ✅ | ✗ | varies |
| Trade reconciliation over FIX (TradeCaptureReportRequest): fills, busts and corrections replayed in order, for a session or the participants its drop copy covers | ✅ | not surveyed | not surveyed |
| Trade price corrections (ExecType G with ExecRefID; average price and stats re-priced) | ✅ | ✗ | varies |
| "Why didn't my order fill?" explanations | ✅ | ✗ | ✗ |
| Live session → replayable scenario file | ✅ | ✗ | separate product |
| Open source, runs offline in one JAR | ✅ (MIT) | ✅ | ✗ |

¹ exchange-core, hftbacktest, exsim, mockexchange, Binance-local-exchange, ismailfer/exchange-simulator;
reviewed from their READMEs in December 2026 ([notes](docs/REDESIGN_NOTES.md)). ² Based on Esprow's
public product pages; not hands-on.

What it is **not**: a production matching engine, a backtester for historical market data, or a
latency benchmark. It models one venue's rules faithfully enough to catch client bugs; it does
not replay real market microstructure. It is fast enough not to be the bottleneck of a functional
load test: one FIX session sustained about 100,000 orders a second, acks included, with 60,000
orders resting (in continuous trading and in a call phase alike), on a 2026 MacBook.

## Quick start

Requires Java 17 and Maven. (Pushing a version tag publishes a ready-built jar to GitHub Releases
and an image to `ghcr.io/alaneel/limitforge`; until the first release, build from source.)

```bash
mvn -q package -DskipTests
```

```bash
java -jar target/limitforge.jar test examples/
```

Tell the story of one order:

```bash
java -jar target/limitforge.jar explain examples/code-to-connect-sample.yaml C2
```

Print every event a scenario produces (add `--json` for JSON lines):

```bash
java -jar target/limitforge.jar run examples/halt-and-reopen.yaml
```

## Test a live trading system

```bash
java -jar target/limitforge.jar serve --venue examples/closing-auction-imbalance.yaml
```

or with Docker: `docker compose up`.

[docs/CLIENT_CHECKLIST.md](docs/CLIENT_CHECKLIST.md) lists the situations a trading system has to
handle (lost and repeated reports, pending states, throttles, halts, trade busts and corrections, overnight orders …) and how to
make each one happen.

- **FIX 4.4 or 4.2** on port 9876 (the BeginString you log on with decides). TargetCompID
  `LIMITFORGE`; your SenderCompID is your participant id.
  NewOrderSingle (D), OrderCancelRequest (F), OrderCancelReplaceRequest (G), OrderStatusRequest (H),
  OrderMassStatusRequest (AF), OrderMassCancelRequest (q), MassQuote (i), QuoteCancel (Z) and TradeCaptureReportRequest (AD) in; ExecutionReport (8),
  OrderCancelReject (9), OrderMassCancelReport (r), MassQuoteAcknowledgement (b), TradeCaptureReportRequestAck (AQ) and TradeCaptureReport (AE) out. Both sides of a trade carry the same SecondaryExecID (527).
  MarketDataRequest (V) subscribes to full-refresh (W) or incremental (X) updates: book depth with
  order counts, trades, open/close/high/low/VWAP/volume, and the indicative price and imbalance
  during auctions. SecurityStatusRequest (e) subscribes to SecurityStatus (f) on halts,
  interruptions and phase changes, and TradingSessionStatusRequest (g) to TradingSessionStatus (h)
  for the venue-wide session (pre-open, open, pre-close, closed, with today's times).
  SecurityListRequest (x) lists the instruments with their lot and tick sizes.
- **Dates**: `--date 2027-01-08` fixes the date of trading day 1 (default: today, or the next trading date on a weekend; UTC), so FIX
  dates are the same on every run; later days skip weekends and the venue's `holidays`, and the venue's `earlyCloses` close some days early.
- **Drop copy**: `--drop-copy RISK` lets session `RISK` receive a copy of every participant's
  execution reports (`--drop-copy DESK=ALGO1,ALGO2` for some of them), with CopyMsgIndicator
  (797)=Y and the owner in OnBehalfOfCompID (115), for testing risk and post-trade systems.
- **HTTP control API** on port 8080. `POST /steps` takes the same steps as a scenario file — your
  test can place the other side of the book, move the clock, halt the symbol, and `expect` the
  outcome. `GET /` lists every route.

```bash
curl -X POST localhost:8080/clock -H 'Content-Type: application/json' -d '{"to": "09:31:00"}'
```

```bash
curl -X POST localhost:8080/steps -H 'Content-Type: application/json' -d '[
  {"sell": {"id": "S1", "by": "MM", "symbol": "XYZ", "qty": 100, "price": "50.10"}},
  {"expect": {"book": {"asks": [["50.10", 100]]}}}
]'
```

```bash
curl localhost:8080/orders/MY-ALGO/ORD-17      # state + explanation
```

```bash
curl -X POST localhost:8080/faults -H 'Content-Type: application/json' -d '{"by": "MY-ALGO", "rejectNext": 2}'
```

```bash
curl -X POST localhost:8080/faults -H 'Content-Type: application/json' -d '{"by": "MY-ALGO", "dropNext": 1}'      # lose the next ack
```

```bash
curl -X POST localhost:8080/faults -H 'Content-Type: application/json' -d '{"by": "MY-ALGO", "duplicateNext": 1}' # send the next report twice (PossResend)
```

```bash
curl -X POST localhost:8080/faults -H 'Content-Type: application/json' -d '{"by": "MY-ALGO", "gapNext": 3}'       # skip 3 sequence numbers: your engine must ask for a resend
```

```bash
curl -X POST localhost:8080/faults -H 'Content-Type: application/json' -d '{"by": "MY-ALGO", "pendingStates": true}' # Pending New/Cancel/Replace before each answer
```

```bash
curl -X POST localhost:8080/faults -H 'Content-Type: application/json' -d '{"by": "MY-ALGO", "disconnect": true}'  # drop the connection
```

```bash
curl localhost:8080/journal > session.yaml      # the whole session, replayable with 'limitforge test'
```

The clock is manual by default: it moves only when the test says so, which makes live sessions
as reproducible as scenario files. `--clock realtime --speed 60` runs it at one virtual minute per
second instead. When a FIX session logs out, its working orders are cancelled
(cancel-on-disconnect).

## From a Java test

No Docker, no HTTP: start a venue inside JUnit, point your FIX engine at it, and assert in the same
syntax as scenario files. A failed `expect` throws `AssertionError` with the order's story.

```java
try (TestVenue venue = TestVenue.start(Path.of("src/test/resources/venue.yaml"))) {
    oms.connect("localhost", venue.fixPort());          // TargetCompID LIMITFORGE
    venue.advanceTo("09:31:00");
    venue.step("sell: {id: S1, by: MM, symbol: XYZ, qty: 100, price: '50.10'}");
    oms.buy("XYZ", 100, "50.10");                       // ClOrdID ORD-1
    venue.expect("orders: {MY-OMS/ORD-1: FILLED}");
}
```

## From Python or any other language

[examples/python](examples/python/) has a standard-library-only FIX 4.4 session and HTTP helper
(~150 lines) and example `unittest` tests. CI runs them against a live venue on every push; they
share no code with the server's FIX engine.

```python
venue = Control("http://127.0.0.1:8080")
fix = FixSession("PY-ALGO", port=9876)
venue.steps({"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 60, "price": "100.10"}})
fix.buy("B1", "DEMO", 100, "100.10")
venue.expect(orders={"PY-ALGO/B1": {"status": "PARTIALLY_FILLED", "cum": 60}})
```

## Scenario files

A scenario is a venue (schedule, instruments, participants) and a list of steps. Steps are
orders (`buy`, `sell`), `cancel`, `amend`, `halt`, `resume`, `failNext`, `cancelAll`, `expect`,
and `at` to move the clock. See [docs/SCENARIOS.md](docs/SCENARIOS.md) for every field, and
[examples/](examples/) for working scenarios:

| Example | Shows |
| --- | --- |
| [background-flow](examples/background-flow.yaml) | a passive order filled over time by a seeded, moving market |
| [market-replay](examples/market-replay.yaml) | a LOBSTER message file as the market: the algo's bid between two recorded orders, filled by the recorded execution of the order behind it, and a recorded halt |
| [closing-auction-imbalance](examples/closing-auction-imbalance.yaml) | hidden MOC orders, imbalance indications, closing price selection |
| [iceberg-orders](examples/iceberg-orders.yaml) | peaks, refills to the back of the queue, hidden quantity in auctions |
| [stop-orders](examples/stop-orders.yaml) | stops off the book, triggering and cascades, a hand-trailed stop limit, rejects, expiry |
| [good-till-date](examples/good-till-date.yaml) | expiry to the second on the virtual clock, before a same-instant auction, after the close |
| [halt-and-reopen](examples/halt-and-reopen.yaml) | trading halt, indicative price during the halt, re-opening auction |
| [volatility-interruption](examples/volatility-interruption.yaml) | price ranges: IOC/FOK cut back, interruption auctions, an extended interruption, an extended closing auction |
| [self-trade-prevention](examples/self-trade-prevention.yaml) | cancel-taker, cancel-maker, cancel-both within an STP group |
| [amend-and-priority](examples/amend-and-priority.yaml) | queue position after amends, too-late cancels, replace below filled quantity |
| [risk-checks-and-faults](examples/risk-checks-and-faults.yaml) | collars, max size, position checks, injected rejects, kill switch |
| [message-throttle](examples/message-throttle.yaml) | per-participant message rate on the virtual clock, recovery after backing off |
| [multi-day](examples/multi-day.yaml) | GTC orders and stops carried into a second day, DAY expiry, GTD expiry today and on a later day, the next opening priced from the previous close |
| [trade-bust](examples/trade-bust.yaml) | an erroneous trade busted after the fact: cum quantity drops, nothing reinstated, positions and stats corrected |
| [post-only](examples/post-only.yaml) | post-only (book-or-cancel) orders: rejected if they would trade, amends refused, deleted when a halt starts |
| [hidden-orders](examples/hidden-orders.yaml) | non-displayed limit orders: absent from market data, behind displayed orders at their price, reached by incoming orders |
| [midpoint-peg](examples/midpoint-peg.yaml) | hidden midpoint pegs: pegged between ticks, crossing at the midpoint, following the quotes, off the book with no midpoint, cancelled at a halt |
| [short-sale-price-test](examples/short-sale-price-test.yaml) | short sale marking (Side 5/6) and the Regulation SHO price test: re-pricing above the bid, following it down, IOC and market short sales |
| [trade-correction](examples/trade-correction.yaml) | a trade corrected to another price: average prices and stats re-priced, quantities kept; an IOC with a minimum quantity |
| [luld](examples/luld.yaml) | US Limit Up-Limit Down price bands: orders re-priced to the band, a market order stopped at it, a limit state left in time, a trading pause with an extended reopening auction |
| [circuit-breaker](examples/circuit-breaker.yaml) | US market-wide circuit breakers: an index instrument 7% down halts every instrument for 15 minutes, re-opening auctions, once per level a day, Level 3 to the close without a closing auction |
| [extended-hours](examples/extended-hours.yaml) | US pre-market and post-market sessions: only eligible orders trade, regular-hours orders wait for the opening auction, extended-hours prints count in volume only, DAY orders expire at the session's end |
| [auction-cutoffs](examples/auction-cutoffs.yaml) | Nasdaq's cutoffs for on-open and on-close orders: late orders rejected as too late, cancels refused after 9:25 and 3:50, the closing auction at 4:00 |
| [price-protection](examples/price-protection.yaml) | Nasdaq's market collar and limit order protection: the rest of a market order cancelled at its collar, a limit order priced too far through the offer rejected, and such a replace refused |
| [risk-controls](examples/risk-controls.yaml) | A participant's credit limit and duplicate check: orders over the limit rejected, a market order's execution that breaches it blocks the participant and cancels its orders; the kill switch blocks another one |
| [odd-lots](examples/odd-lots.yaml) | US round lots: bids of 25, 25 and 60 quoted as 100 at the third price, an odd-lot sell taking the better bid, a midpoint peg trading with an odd lot inside the quote, a $400 stock's 40-share round lot |
| [tick-table](examples/tick-table.yaml) | tick sizes by price band (0.0001 below 1.00, 0.01 from 1.00): refused off-band prices, the short sale floor and a midpoint across the band edge |
| [mass-quotes](examples/mass-quotes.yaml) | a market maker's mass quotes: an update keeping its place only if it does not grow, size 0 withdrawing a side, a crossed entry rejected and withdrawing the quotes it names |
| [market-maker-protection](examples/market-maker-protection.yaml) | quotes pulled after 200 traded within a second against a limit of 150, the next quote in that symbol refused while the other symbol's goes ahead, and a reset |
| [code-to-connect-sample](examples/code-to-connect-sample.yaml) | the 17-order sample day of the Code to Connect matching-engine challenge; reproduces the challenge's reference output exactly |

## Market model

The rules are written down with their sources in [docs/RULES.md](docs/RULES.md). In short:

- Price, display, time priority; limit, market, iceberg, hidden, stop and stop limit orders; DAY, GTC, GTD, IOC,
  FOK, at-the-open and at-the-close.
- Opening call → opening auction → continuous trading → closing call → closing auction, for as
  many days as a scenario needs (GTC orders carry over). Auction
  price: maximum executable volume, then minimum surplus, then the surplus side, then the reference
  price (Deutsche Börse T7 14.1 Xetra market model §11.1.1), checked against the worked examples in
  that document.
- One tick per instrument, or a tick table by price band (as in US Rule 612: 0.0001 below 1.00,
  0.01 from 1.00); auctions, flows and the short sale price test step along the same grid.
- Indicative price, paired quantity and imbalance published during every call phase.
- Optional volatility interruptions (T7 Xetra §9): an execution outside the dynamic or static price
  range starts a call phase and an auction instead; auctions priced out of range are extended.
- Optional US Limit Up-Limit Down bands (LULD Plan, Nasdaq Rule 4120): orders priced through a
  band rest at it, market orders stop there, 15 seconds in a limit state pause trading for five
  minutes, and the reopening auction must be inside the collars or the pause is extended.
- Optional US market-wide circuit breakers (NYSE Rule 7.12): an index instrument's fall of 7%, 13%
  or 20% from its previous close halts every instrument, for 15 minutes or (Level 3) the rest of
  the day; the operator can trigger the same halts.
- Optional auction cutoffs as at NYSE, Nasdaq and Cboe: from set times before the opening and
  closing auctions, new on-open/on-close orders are rejected and their cancels refused (and, in
  the pre-market session, those of regular-hours orders waiting for the open).
- Optional price protection as at Nasdaq, NYSE and Cboe: a market order trades only up to its
  collar from the best price on arrival and the rest is cancelled; a limit order priced too far
  through the best offer or bid is rejected.
- Optional pre-trade risk controls per participant, as US exchanges offer them: maximum order
  notional, a daily credit limit (open orders plus executions) that blocks order entry when
  breached and can cancel open orders, a duplicate order check and restricted symbols; and a kill
  switch that blocks a participant and cancels its orders.
- Optional US round lots (Reg NMS Rule 600(b)(93): 100, 40, 10 or 1 shares by price): orders of
  any size trade as usual, but the quote, which pegs, the short sale price test, Limit Up-Limit
  Down and price protection go by, is built up from the best price to a round lot; odd-lot trades
  count in volume only, not in the last price, high, low, reference prices or the price test trigger.
- Optional US extended hours (Nasdaq, NYSE Arca and Cboe practice): a pre-market session before the
  opening auction and a post-market session after the closing auction, where only orders flagged
  eligible trade; regular-hours orders wait off the book for the open, and extended-hours trades
  count in volume but not in the last price, high or low (Form T).
- Self-trade prevention decided by the incoming order's mode (as on Binance and Coinbase).
- Trade busts: the venue can cancel a trade later; orders are not reinstated (as at Xetra, CME
  and Nasdaq), so CumQty drops while LeavesQty stays.
- Amend: reducing quantity keeps priority; anything else loses it. Replacing below the filled
  quantity completes the order (FIX 4.4 order state matrices).
- Optional seeded background flow: a market maker re-quoting around a random-walking mid and
  takers crossing the spread, on the virtual clock, identical on every run.
- Optional recorded market data: LOBSTER message files played in on the virtual clock;
  executions trade against the book as it is, so a test order ahead in the queue fills first.
- Deterministic: one event loop, a virtual clock, randomness only from seeds. A seeded fuzz test
  checks book invariants and identical replays across thousands of random orders.

## Project layout

```text
src/main/java/limitforge/core       order book, matching, auctions, venue state machine
src/main/java/limitforge/scenario   scenario parser, runner, expectations, explanations
src/main/java/limitforge/gateway    FIX acceptor (QuickFIX/J), HTTP API, live event loop
src/main/java/limitforge/cli        limitforge test | run | explain | serve
examples/                           scenarios, run in CI
```

## License

MIT, see [LICENSE](LICENSE).
