# Scenario files

A scenario is a YAML file with a venue and a list of steps. `limitforge test` runs it and checks
its `expect` steps; `limitforge run` prints every event; `limitforge explain FILE ID` tells one
order's story. The HTTP API's `POST /steps` accepts the same steps.

Unknown keys are errors (a typo such as `quantity:` for `qty:` is reported with its step number
rather than silently ignored). Prices may be written as strings or numbers; they are read as exact
decimals either way. Times are `HH:MM:SS` (quoting them is optional).

## Venue

```yaml
name: Closing auction with market-on-close imbalance
description: Optional free text.
venue:
  start: "15:50:00"        # virtual time when the scenario starts (default 08:00:00)
  open: "09:30:00"         # opening auction, then continuous trading (default 09:30:00)
  closingCall: "16:00:00"  # continuous trading ends, closing call starts (default 16:00:00)
  close: "16:05:00"        # closing auction, then closed (default 16:05:00)
  stp: NONE                # default self-trade prevention mode (default NONE)
  autoRegister: true       # unknown participants are created on first use (default true)
  date: "2027-01-08"       # date of day 1 for FIX messages, a trading date (default: today or the next trading date, UTC)
  holidays: ["2027-01-11"] # dates without trading; later days also skip weekends
  earlyCloses: {"2027-12-24": "13:00"} # closing auction earlier that day (needs date)
  circuitBreaker: {index: SPX} # this instrument's fall from its previous close halts every instrument (7%, 13%, 20%)
  preMarket: "04:00:00"    # US extended hours: a pre-market session from then to the open (default: none)
  postMarket: "20:00:00"   # and a post-market session from the close to then (default: none)
  cutoffs: NASDAQ          # auction-only order cutoffs: NYSE, NASDAQ, CBOE, or times before the auction,
                           #   {marketOnOpen, limitOnOpen, cancelOnOpen, marketOnClose, limitOnClose, cancelOnClose: 10m}
  priceProtection: NASDAQ   # market order collar and limit order price protection: NASDAQ, NYSE, CBOE, or
                           #   {marketCollar: {percent: 5, minimum: "0.25"}, limitProtection: {percent: 10, minimum: "0.50"}}
instruments:
  - symbol: XYZ
    tick: "0.01"           # price increment (default 0.01)
    # ticks: {"0": "0.0001", "1.00": "0.01"}  # or a tick per price band, instead of tick:
    #                        band start price → tick; the first band starts at 0, each band on its own and the lower band's tick
    lot: 1                 # quantity increment (default 1)
    currency: USD          # checked against participants' currencies, if they list any
    reference: "50.00"     # reference price for collars and auctions until the first trade
    collarPercent: 10      # reject limit prices more than 10% from the reference
    dynamicRangePercent: 2 # a trade more than 2% from the last price interrupts trading instead
    staticRangePercent: 5  # the same, 5% from the last auction price (or the reference)
    interruption: 2m       # call phase of a volatility interruption (default 2m)
    luld: 1                # US Limit Up-Limit Down price bands, Tier 1 or 2 (default: none)
    roundLot: US           # quote unit: shares, or US for the Reg NMS tier of the reference price;
                           # odd lots still trade, the quote adds levels up to a round lot (default: the lot)
participants:              # optional; needed only for limits, STP groups or positions
  - id: ALGO
    stpGroup: FIRM         # STP group (default: own id); needs an STP mode to have any effect
    stp: CANCEL_TAKER      # this participant's default STP mode
    positionCheck: true    # sells may not exceed the position held
    positions: {XYZ: 300}  # starting positions
    currencies: [USD]      # instruments in other currencies are rejected
    maxOrderQty: 1000      # larger orders are rejected
    maxMessagesPerSecond: 50  # new orders, cancels and amends per second of virtual time; more are THROTTLED
    risk:                  # pre-trade risk settings (see RULES.md, Pre-trade risk controls)
      maxOrderNotional: "1000000"  # price (or last trade) times quantity; larger orders are EXCEEDS_MAX_NOTIONAL
      creditLimit: "5000000"       # open orders plus today's executions; over it: CREDIT_LIMIT, then BLOCKED
      cancelOnBreach: true         # a breach also cancels the participant's orders
      maxDuplicates: 3             # identical orders in a row (symbol, side, type, prices, quantity) beyond the first
      duplicateWindow: 1s          # ... within this long of the previous one (default 1s)
      restrictedSymbols: [ABC]     # orders in these are RESTRICTED_SYMBOL
    quoteProtection:       # market maker protection (see RULES.md, Market maker protection)
      window: 1s           # fills of its quotes this long before the latest one count
      volume: 500          # more quantity than this traded in the window pulls its quotes in that symbol
      fills: 10            # ... more fills than this
      percent: 200         # ... or more than this, each fill as a percentage of the size quoted, added up
```

A scenario with one instrument may leave `symbol` out of its orders.

## Background flow

Without flow, the book only changes when a step changes it. `flows` adds a seeded market for an
instrument, so an algo under test sees prices move and gets filled (or not) by other traders,
identically on every run:

```yaml
flows:
  - symbol: XYZ
    seed: 42           # same seed, same market (default 1)
    every: 5s          # one tick per 5 s of virtual time: "500ms", "2m", "00:00:05" (default 5s, minimum 100ms)
    mid: "50.00"       # starting mid (default: the instrument's reference price)
    levels: 3          # quotes per side (default 3)
    spread: 2          # ticks between best bid and best ask (default 2)
    volatility: 1      # the mid moves by up to this many ticks per tick (default 1)
    lots: [1, 10]      # size of each quote and taker order, in lots (default 1–10)
    takers: 0.3        # chance per tick of an order that crosses the spread (default 0.3)
    maker: FLOW-MM-XYZ # participant ids (these are the defaults)
    taker: FLOW-TK-XYZ
```

Each flow needs its own maker and taker ids (two flows on one instrument need different ones).
Flow participants trade with each other and with everyone else, so `trades` expectations see
their trades too; expect your own orders by id instead. How the clock is moved — one jump or many
small steps — does not change the flow. See [docs/RULES.md](RULES.md#background-flow) for the
model.

## Recorded market data

`replays` plays a LOBSTER message file (order-by-order Nasdaq data from lobsterdata.com) into an
instrument, so the market around the algo is a real one, still identical on every run:

```yaml
replays:
  - symbol: XYZ
    file: data/XYZ_message.csv  # relative to the scenario file
    offset: 0s       # added to every message time, whole milliseconds (default 0), e.g. to move 09:30 to the venue's open
    day: 1           # the trading day it plays on (default 1)
    executions: trade  # trade (default): executions trade against the book; remove: they only shrink the recorded order
    maker: REPLAY-MM-XYZ  # participant ids (these are the defaults)
    taker: REPLAY-TK-XYZ
```

Instead of `file`, `messages` takes the lines inline (a YAML block with `|`), handy for short
tests. A replay needs at least one message. The recorded orders belong to the maker with ClOrdIDs `L<order id>`, so a step can expect
one as `"REPLAY-MM-XYZ/L5"`. Messages that cannot be applied are skipped and counted in the
`ReplayFinished` event (`skipped: {unknownOrder: 1}`). Replay participants need ids of their own,
different from any flow's or other replay's. A recorded journal names the file by its absolute
path (inline messages are written inline), so keep the file where it is to replay the journal.
See [docs/RULES.md](RULES.md#market-data-replay) for how each message type is applied.

## Steps

Each step is a mapping with one action, and optionally `at` to move the clock first. A step with
only `at` just moves the clock. Moving the clock runs every phase change and auction scheduled
in between, in order. Time never moves backwards.

```yaml
steps:
  - buy:  {id: B1, by: FUND, symbol: XYZ, qty: 100, price: "50.00"}
  - {at: "10:15:00", sell: {id: S1, by: MM, qty: 100}}     # market order (no price)
  - at: "16:05:00"
```

| Action | Fields | Notes |
| --- | --- | --- |
| `buy`, `sell` | `id`, `by`, `symbol`, `qty`, `price`, `tif`, `type`, `stp`, `display`, `expire`, `expireDay`, `stop`, `minQty`, `postOnly`, `short`, `hidden`, `extendedHours` | No `price` → market order. `stop` makes a stop order (with `price`, a stop limit order) that waits off the book until a trade reaches it. `display` makes it an iceberg showing that much at a time. `minQty` (IOC only): cancelled without trading unless at least that much can trade on arrival. `postOnly: true` (limit DAY/GTC/GTD, continuous trading only): rejected if it would trade on arrival, cancelled when a call phase starts. `short: true` or `short: exempt` (sells only) marks a short sale; see the short sale price test in RULES.md. `hidden: true` (limit DAY/GTC/GTD, not an iceberg) makes a non-displayed order. `extendedHours: true` (limit orders, not OPG or ATC) makes the order eligible for the pre-market and post-market sessions; others wait off the book during them (see [RULES.md](RULES.md#extended-hours)). `type: MIDPOINT_PEG` (DAY, IOC or FOK, continuous trading only) makes a hidden midpoint peg; `price`, if given, is its limit, and an `amend` with `price` changes the limit. `tif: GTD` needs `expire` (a time today), `expireDay` (a trading day, 1 the first: good until that day's close) or both. `tif`: `DAY` (default), `GTC`, `GTD`, `IOC`, `FOK`, `OPG` (alias `MOO`, `LOO`, `AT_THE_OPEN`), `ATC` (alias `MOC`, `LOC`, `AT_THE_CLOSE`). `stp` overrides the participant's mode. |
| `cancel` | `id`, `by`, `as` | `as` is the cancel request's own ClOrdID (optional). |
| `amend` | `id`, `by`, `qty`, `price`, `stop`, `as` | Cancel/replace. `stop` changes a stop order's stop price before it triggers. `as` is the new ClOrdID; the default is `<id>#<n>`, e.g. `A1#2` for the order's second id. The order can be referred to by any of its ids. |
| `halt` | symbol | Only during continuous trading. |
| `restrictShortSales` | symbol | Starts the short sale price test for today and the next trading day, as the listing market would. |
| `resume` | symbol | Re-opens through an auction if the market is in continuous trading. Also ends an extended volatility interruption with its price determination. Refused during a market-wide halt. |
| `marketWideHalt` | level `1`, `2` or `3`, or `{level: 1}` | Halts every instrument as a market-wide circuit breaker of that level would: Level 1 and 2 for 15 minutes (only up to 3:25 p.m., 35 minutes before the closing call), Level 3 for the rest of the day. Only in continuous trading hours, once per level a day. See [RULES.md](RULES.md#market-wide-circuit-breakers). |
| `nextDay` | `true` | Ends the day (running the close if it has not happened) and starts the next at the venue's start time; `at` times start again from there. GTC orders and GTD orders for a later day carry over; GTD orders due today expire. See [RULES.md](RULES.md#trading-day). |
| `bust` | trade id, or `{trade: id}` | The venue cancels the trade (an erroneous trade). Trade ids are shown on each `TRADE` line. Positions and statistics drop it; the orders' cum quantity drops, but nothing goes back on the book. See [RULES.md](RULES.md#trade-busts). |
| `correct` | `{trade: id, price: "100.05"}` | The venue corrects the trade's price. Quantity and positions stay; the orders' average price and the statistics count it at the new price. Today's trades only, not busted ones. |
| `failNext` | `by`, `count`, `text` | The participant's next `count` orders are rejected with code `INJECTED`. |
| `block` | a participant, or `by`, `cancel` | The kill switch: the participant's new orders and replaces are rejected `BLOCKED` (cancels are not) until `unblock`; with `cancel: true` its working orders are cancelled too, except auction-only orders past their cancel cutoff. |
| `unblock` | a participant, or `by` | Lifts a block, the kill switch's or a credit limit breach's (still over the limit, it is blocked again at once). |
| `cancelAll` | `by`, `symbol`, `side`, `reason` | Cancels the participant's working orders — all of them, or only in `symbol` and/or on `side`. `reason` defaults to `ADMIN`; `CANCEL_ON_DISCONNECT` models a dropped session, `MASS_CANCEL` the owner's own mass cancel. |
| `quote` | `by`, `id`, `reset`, `entries` (each `symbol`, `id`, `bid`, `bidSize`, `offer`, `offerSize`), or one entry inline (`symbol`, `entry`, `bid` …) | A mass quote: sets the participant's quote per instrument and side (size 0 withdraws a side, a side not given stays). `id` defaults to `Q1`, `Q2` … per participant, an entry's `id` to its symbol; the quote sides' client order ids are `<id>:<entry id>:B` and `:S`. `reset: true` first lifts tripped market maker protection; with no entry, that is all it does. See [RULES.md](RULES.md#mass-quotes). |
| `cancelQuotes` | a participant, or `by`, `symbols` (a symbol or a list), `reason` | Withdraws the participant's quotes, all of them or only in `symbols`. `reason` defaults to `MASS_CANCEL`; with it, `RISK_LIMIT` or `KILL_SWITCH`, quotes past their cancel cutoff stay, as orders do for `cancelAll`. |
| `expect` | see below | Checks; does not change anything. |

## Expectations

```yaml
  - expect:
      trades: [{qty: 300, price: "50.10", buyer: FUND, seller: ARB}]
      orders: {MOC1: FILLED, S1: {status: EXPIRED, cum: 100}}
```

**Event expectations** look only at events since the previous `expect` step:

| Key | Matches |
| --- | --- |
| `trades` | the list of trades, in order and with the same length |
| `rejects` | the list of rejected orders, in order and with the same length |
| `noTrades: true` | no trades |
| `events` | events that occur in this order, possibly with others in between |

**State expectations** look at the venue now:

| Key | Matches |
| --- | --- |
| `orders` | per order id: a status (`FILLED`) or fields (`{status: …, cum: …, leaves: …, ahead: …}`). Use `participant/id` if two participants used the same id. An id reused on a later day means today's order. |
| `book` | `{bids: [[price, qty], …], asks: […]}`, aggregated by price level, best first |
| `phase` | `OPENING_CALL`, `CONTINUOUS`, `CLOSING_CALL`, `HALTED`, `VOLATILITY_INTERRUPTION`, `CLOSED`, `PRE_MARKET`, `POST_MARKET` |
| `positions` | `{participant: {symbol: qty}}` |
| `auction` | the last completed auction: `auction`, `price`, `volume`, `surplus`, `surplusSide`, `rule` |
| `indication` | the current indicative auction price during a call phase, or `none` |
| `stats` | `open`, `close`, `high`, `low`, `last`, `volume`, `trades`, `vwap` |
| `day` | the trading day, 1 until the first `nextDay` |

With several instruments, key `book`, `phase`, `auction`, `indication` and `stats` by symbol:
`book: {XYZ: {asks: …}}`.

Objects match when every field you wrote matches; fields you leave out are not checked, also for
objects inside lists (`entries: [{entryId: X, code: QUOTE_PROTECTION}]` in a `QuoteAcknowledged`).
Lists must have the same length. Write
`none` (or `null`) to expect a missing value. Short names are accepted for common fields: `qty`,
`cum`, `leaves`, `avgPx`, `tif`, `type` (order type), `ahead` (displayed quantity ahead in the
queue at the same price), `display` (iceberg peak size), `min` (minimum quantity), `postOnly`, `shortSale` (`SHORT`, `SHORT_EXEMPT` or none), `pegLimit` (a midpoint peg's limit; its `price` is where it is pegged now, none while there is no midpoint), `extendedHours`, `held` (accepted but waiting off the book: an at-the-close order before the closing call, a regular-hours order during an extended-hours session), `stop`, `busted` (quantity of busted
trades), `trade` (trade id), `paired`, `surplus`, `id`, `by`, `open`, `close`. Enum values (status, side, codes,
reasons, …) ignore case and accept spaces or hyphens for underscores (`partially filled`); ids
and participant names must match exactly. Run `limitforge run FILE --json` to see every field of every
event.

## Reading failures

```text
  FAIL  examples/broken.yaml  Cancel/replace and time priority
        step 9: trades[1].seller — expected B, got C
        step 13: orders.C1.status — expected NEW, got FILLED
            C1: sell 100 XYZ @ 10.00 DAY by C (venue order 3)
              10:00:00  accepted
              ...
```

Given a directory, `limitforge test` runs every `.yaml`/`.yml` file in it. Files that share no
top-level key with a scenario, and venue files without `steps`, are listed as `SKIP` with the
reason; anything else that fails to parse is reported as invalid, so a misspelt key never makes a
scenario disappear silently.

Each failure names the step number (counting from 1), the path of the field and both values.
Failures about an order include that order's story. Exit codes: 0 all passed, 1 an expectation
failed, 2 a scenario file is invalid. `--junit report.xml` writes a JUnit XML report for CI.

## Recording a session

`GET /journal` on a running server returns everything it received, over FIX or HTTP, as a
scenario file with the virtual time of each command. Add `expect` steps to turn a manual
exploratory session, or a bug seen in an integration run, into a regression test.
