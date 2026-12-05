# Market model

What LimitForge does, and where each rule comes from. The goal is a venue that behaves like a
real one in the ways that break client software; where LimitForge simplifies, this page says so.

## Trading day

| Time | Phase | What happens |
| --- | --- | --- |
| `start` … `open` | `OPENING_CALL` | Orders are collected without matching; indicative prices are published. |
| `open` | opening auction | One uncrossing at a single price, then `CONTINUOUS`. Unfilled market and at-the-open orders are cancelled (`AUCTION_REMAINDER`). |
| `open` … `closingCall` | `CONTINUOUS` | Price-time priority matching. At-the-close orders are held, hidden. |
| `closingCall` … `close` | `CLOSING_CALL` | Held at-the-close orders join; collection without matching; indications. |
| `close` | closing auction | Uncrossing, then `CLOSED`. Unfilled market and at-the-close orders end with `AUCTION_REMAINDER`, DAY orders expire, GTC orders stay. |

With US extended hours a pre-market session takes the opening call's place and a post-market
session follows the close (see [Extended hours](#extended-hours)).

A **halt** (`HALTED`) is a call phase: orders are accepted and indications published, but nothing
trades. **Resume** runs a re-opening auction and returns to continuous trading. A **volatility
interruption** (`VOLATILITY_INTERRUPTION`, below) is another call phase, started by the venue
itself when a price would move too far.

**Several days**: the `nextDay` step (`Venue.nextDay()`) ends the day and starts the next one at
the venue's start time, with the same schedule (or an earlier close on an early close day, below).
If the close has not happened yet, the clock first
moves through it, running the closing call and auction.
- DAY orders have expired at the close. GTD orders due that day that are still working (their
  expire time was after the close) expire at the roll; GTD orders for a later day carry over.
- GTC orders, including waiting stops and icebergs, carry over with their time priority.
- Each instrument's reference price for auctions and the static price range is the price of its
  last trade, normally the closing auction price. A later bust or correction does not change it.
- Statistics, message rate windows and the indicative price start afresh. Positions carry over.
- Only the current day's trades can be busted or corrected.
- Event times restart from the start time, and a `DayStarted` event marks the boundary. FIX
  dates (TransactTime, ExpireTime, market data MDEntryDate) move to the next trading date.
  SendingTime (52) is the FIX engine's wall-clock time.
- **Trading calendar**: day 1 is the venue's `date`, which must be a trading date (by default the
  first trading date on or after the day the server starts, UTC: started on a Saturday, it trades
  for Monday); later days skip Saturdays, Sundays and the venue's `holidays`. A Friday's next day is Monday, or
  Tuesday if Monday is a holiday. The venue itself only counts days; the calendar decides the
  dates FIX messages carry and which day a FIX expiry date names.
- **Early closes**: the venue's `earlyCloses` (`{"2027-12-24": "13:00"}`, needs `date`) move a
  trading date's closing auction to an earlier time; the closing call starts the usual interval
  before it (with the default 16:00 / 16:05, at 12:55). DAY orders, and GTD orders due that day
  without an expire time, expire at the early close; a GTD order with a later time that day
  expires at that time or at the roll, as after any close. The early close must be after the
  venue's start time. `GET /state` shows today's closing call and close.
- A closing auction in a volatility interruption closes when the interruption ends, so `nextDay`
  first moves the clock through it. One whose interruption is extended (its price still outside
  the static range at the end) has not closed: `nextDay` refuses until it is resumed, after the
  clock has moved through the close.
- ClOrdIDs need only be unique within a day: those of orders finished on an earlier day may be
  used again (FIX requires uniqueness within a trading day). Working orders keep theirs. Lookups
  by an id find today's order, or else the latest earlier one.
- A flow's first tick of a day is one interval after the start time; it does not tick past
  midnight, and its interval must be less than a day.
- The live server sends subscribers the day's close (prices, statistics, the closed session)
  before the roll, then the new day.

Simplifications: call phases end exactly on schedule (Xetra ends them at a random point after a
minimum duration — LimitForge does not, to stay deterministic). Every day has the same schedule
except early closes; the calendar skips weekends and the listed holidays, and has no other
special days.

## Orders

- Types: limit, market, stop, stop limit, midpoint peg. Time in force: DAY, GTC, GTD, IOC, FOK (continuous
  trading only), at-the-open (opening call only), at-the-close.
- A GTD order expires at its expire time on the virtual clock (`EXPIRED`). At that instant it is
  no longer valid, so it expires before a phase change, auction or flow tick due at the same
  time; orders expiring together go in order of entry. One that expires after the close survives
  the close, like GTC. It may name a later trading day (`expireDay`, numbered from 1), with or
  without a time; without one it is good until the end of that day's session and expires at its
  close, like a DAY order on that day. One whose time on its day comes at or before the session
  starts expires at the end of the previous day. The expiry must be later than now, and only GTD
  orders take one (`INVALID_EXPIRE_TIME`).
- A market order that finds no liquidity in continuous trading is cancelled (`NO_LIQUIDITY`); an
  IOC remainder is cancelled (`IOC_REMAINDER`); a FOK that cannot fill completely is cancelled
  without trading (`FOK_UNFILLED`).
- An IOC may name a minimum quantity (`minQty:` in scenarios, MinQty 110 over FIX): unless at
  least that much can trade on arrival within its limit, it is cancelled without trading
  (`MIN_QTY_UNFILLED`); otherwise it trades as much as it can and the rest is cancelled
  (`IOC_REMAINDER`). The check counts liquidity the same way as for FOK (icebergs' hidden
  quantity, self-trade prevention, price ranges). It must be a whole number of lots, no more than
  the order quantity, and only on IOC orders (FOK is all or nothing already; a FOK whose MinQty
  equals its quantity is accepted); otherwise the order is rejected (`INVALID_MIN_QTY`).
- A limit order may be post-only (`postOnly: true` in scenarios, ExecInst 18 = 6 over FIX; Xetra's
  book-or-cancel, T7 Xetra 5.3): it only adds liquidity. It is accepted only in continuous trading
  (`TIF_NOT_ALLOWED_IN_PHASE`, or `MARKET_CLOSED` after the close) and only if it would not trade
  on arrival: a buy priced at or above the best offer, or a sell at or below the best bid, is
  rejected without entering the book (`WOULD_TAKE_LIQUIDITY`). The check is on price alone, so
  it applies even when the best offer is the participant's own. An amend to a price that would
  trade is refused the same way and the order stays as it was. A resting post-only order is
  cancelled (`POST_ONLY_CALL_PHASE`) when a call phase starts — a halt, a volatility interruption
  or the closing call — because whatever trades in an auction is not passive. Only limit orders
  that are DAY, GTC or GTD can be post-only (`INVALID_POST_ONLY`); an iceberg can. Every day ends
  with the closing call, so a post-only order never outlives its day: GTC and GTD are accepted, as
  on Xetra, but end at the closing call at the latest.
- A limit order may be hidden (`hidden: true` in scenarios, ExecInst 18 = N over FIX as on NYSE
  Pillar; Cboe uses DisplayIndicator 9479 = I and Nasdaq DisplayInst 9140 = N, venue-specific
  tags that the FIX 4.2/4.4 dictionaries reject, and MaxFloor 0 means "display everything" on
  Cboe): it rests in the book at its price but is never displayed — market data, `/book`, depth
  order counts and queue positions leave it out, as Nasdaq ITCH and Cboe PITCH send no Add Order
  for it. Trades with it are reported like any other. At its price it ranks behind every
  displayed order, even later ones: price, then display, then time (Nasdaq Rule 4757(a)(1), Cboe
  BZX Rule 11.12(a), NYSE Arca Rule 7.36). Hidden orders and midpoint pegs share one time
  priority behind the displayed ones, as at Nasdaq; Cboe ranks hidden limit orders before pegs. A
  hidden order that loses its time priority (a price change, a larger quantity, a short sale
  re-priced under the price test) goes to the back of the hidden queue. It takes part in auctions
  with its whole quantity, after displayed orders at the same price (Nasdaq crosses; Cboe BZX
  Rule 11.23); NYSE Arca's non-displayed orders do not. Only DAY, GTC and GTD limit orders can be
  hidden, and not icebergs (`INVALID_DISPLAY_QTY`); a hidden order can be post-only, as on Cboe.
  In one book a hidden order priced through the other side simply trades on arrival; the US
  venues' rules for hidden orders that lock or cross the national best bid or offer (price
  slides, no execution against a displayed order at the locking price) are about other venues'
  quotes and do not apply. Over FIX, ExecInst N is echoed on every report of the accepted order,
  cannot be added or dropped by a replace, and is redundant with M (and `hidden: true` with
  `type: MIDPOINT_PEG`): a midpoint peg is never displayed.
- A midpoint peg (`type: MIDPOINT_PEG` in scenarios, OrdType 40 = P with ExecInst 18 = M over
  FIX; Nasdaq Rule 4703(d), the managed form) is never displayed: market data, `/book` and
  queue positions leave it out. It is priced at the midpoint of the quoted bid and offer (the best
  displayed ones, or with a round lot larger than the lot the round-lot quote: see
  [Odd lots and round lots](#odd-lots-and-round-lots)) — between ticks if need be (100.00 / 100.01 gives 100.005), as Nasdaq allows for midpoint
  executions — or at its optional limit (`price`) when that is less aggressive. Whenever the
  quotes move it is re-pegged (`OrderRepriced`) with a new place in the queue, and may
  trade as a new order would; since the midpoint lies inside the quoted spread, it can only
  meet pegs on the other side (which is how two pegs cross at the midpoint), or odd lots priced
  inside a round-lot quote. Incoming orders meet
  it by price like any resting order, so a sell priced at or below a buy peg's price trades with
  it first, at the peg's price, before the displayed bid. With no quote on one side there is
  no midpoint: a DAY peg waits off the book (`OrderRepriced` with no price) until there is one,
  and an IOC or FOK one is cancelled (`NO_MIDPOINT`). (Nasdaq cancels a peg that finds no price
  within a second; here it waits.) Pegging only works in continuous trading: a peg is refused
  in any other phase (`TIF_NOT_ALLOWED_IN_PHASE`, or `MARKET_CLOSED`), and a working one is
  cancelled (`PEG_OUTSIDE_CONTINUOUS`) when an auction call, a volatility interruption or a halt
  starts, so pegs never trade in auctions. Only DAY, IOC and FOK pegs are accepted
  (`INVALID_TIME_IN_FORCE`); a peg cannot be an iceberg, post-only or a stop. At a price it ranks
  behind every displayed order there, whenever entered (Nasdaq ranks displayed orders ahead of
  non-displayed ones), then by time. When the quotes move, every peg moves first and then the
  moved ones trade, so pegs that cross meet at the new midpoint, whichever came first. An amend may change
  the quantity or the limit (the limit cannot be removed); it keeps its place only if the price
  it is pegged at stays and the quantity does not go up. A post-only order that would meet a
  peg is refused without revealing the peg's price (`… would trade against hidden liquidity`).
  Trades between ticks make the last price, and so the reference price, between ticks too; when
  such a reference price decides an auction price, it is first rounded to the nearest tick
  (half up). A trade correction must still be on the tick grid.
- Tick sizes can depend on the price (a tick table, `ticks` in a scenario): each band starts at
  a price and has its own tick, the first band at 0. This is how US [Rule 612](https://www.law.cornell.edu/cfr/text/17/242.612) works (quotes in
  0.0001 below 1.00, 0.01 from 1.00; since the 2024 amendment 0.005 for stocks with a narrow
  average spread, which a fixed table per instrument can express), and how the EU tick size regime
  and the Tokyo Stock Exchange set ticks. A band must start on its own tick and on the tick of the
  band below, so the grid has no gaps: one tick up from 0.9999 is 1.00, one tick down from 1.00 is
  0.9999. A price must be on the tick of the band it is in (1.005 is refused, `… not a multiple of
  the tick size 0.01 at 1.005`), and every price is written with the decimals of its own band
  (0.9999, 1.00). Everything that steps along the grid uses the same table: auction candidates
  and the rounding of a reference price between ticks, the short sale price test's "one tick above
  the bid", background flows (spread, levels and moves count ticks, so a flow's spread in money
  changes as it crosses a band), and trade corrections. Midpoint pegs and their trades are the
  exception: they are at the exact midpoint, one decimal more than the tick when both quotes are
  in one band, more across a band edge (0.9999 / 1.01 gives 1.00495).
- Admission checks, in order: known participant, message throttle (`THROTTLED`), ClOrdID present and unused, known symbol, side,
  a blocked participant (`BLOCKED`), a restricted symbol (`RESTRICTED_SYMBOL`), injected faults (`failNext`), quantity a positive multiple of the lot and at most 10¹², price (positive, on tick,
  within the collar around the reference price; a peg's limit is optional), currency permitted, maximum order quantity, the
  participant's risk limits (`EXCEEDS_MAX_NOTIONAL`, `DUPLICATE_ORDER`, `CREDIT_LIMIT`),
  iceberg display quantity (`INVALID_DISPLAY_QTY`), minimum quantity (`INVALID_MIN_QTY`), post-only order type
  (`INVALID_POST_ONLY`), GTD expiry (`INVALID_EXPIRE_TIME`), midpoint peg time in force (`INVALID_TIME_IN_FORCE`),
  phase/TIF compatibility (`MARKET_CLOSED` after the close;
  post-only and pegs in continuous trading only), auction cutoffs (`TOO_LATE`), limit order price
  protection (`PRICE_PROTECTION`), post-only not crossing (`WOULD_TAKE_LIQUIDITY`), market short sale
  or short midpoint peg under the price test (`SHORT_SALE_PRICE_TEST`), position check for long sales. The first
  failing check is the reject code.
- The reference price is the instrument's configured reference until the first trade, then the
  last trade price (auction or continuous) ([last-sale eligible](#odd-lots-and-round-lots)).
- Message throttle: a participant with `maxMessagesPerSecond` may send at most that many new
  orders, cancels and replaces in any one second of virtual time (a sliding window, so no burst
  larger than the limit fits anywhere). One more is rejected `THROTTLED` and is not counted, so a
  client that backs off gets through one second after the messages that filled the window.
  Messages rejected for other reasons do count: the venue still had to process them. Mass
  cancels and cancel-on-disconnect are never throttled, so a throttled client can always pull its
  orders. Real venues cap message rates too (Binance rejects excess orders with error -1015, for
  example); their windows, limits and which messages count differ, so set the limit to the one
  your venue publishes. Under `serve` with a realtime clock, a virtual second is one wall-clock
  second divided by `--speed`.

## Stop orders

From T7 Xetra §5.2.1. A stop (market) or stop limit order carries a stop price.

- Until triggered it waits off the book: not displayed, not in auctions, not counted by FOK or
  queue positions. It is acknowledged as `NEW`.
- It triggers when a trade ([last-sale eligible](#odd-lots-and-round-lots)), in continuous trading or an auction, is at or above the stop price
  for a buy, at or below for a sell. Only trades after it was entered (or its stop price last
  amended) count; a stop price already passed waits for the next trade beyond it. Nothing
  triggers at or after the close, so the closing auction's trades trigger no stops.
- Triggered, it enters as an incoming market (stop) or limit (stop limit) order with a new time
  priority, under every rule an incoming order meets: self-trade prevention, price ranges and
  volatility interruptions, market orders with no liquidity cancelled (`NO_LIQUIDITY`). In a call
  phase it joins the book for the auction.
- Stops triggered by the same trades enter in the order they were entered. Trades they make can
  trigger further stops, which enter next (a cascade), all within the command that started it.
  Each trigger is an `OrderTriggered` event with the price of the first trade that reached it.
- Only DAY, GTC and GTD: "execution conditions and trading restrictions are not supported for
  stop orders" (§5.2.1), so IOC, FOK, at-the-open and at-the-close are rejected
  `INVALID_TIME_IN_FORCE`. A missing or off-tick stop price, or a stop price on another order
  type, is rejected `INVALID_STOP_PRICE`. Stop limit orders cannot be icebergs.
- An amend may change a waiting stop's quantity, stop price and (stop limit) limit price. Once
  triggered it amends like the market or limit order it became, and its stop price is fixed.
- A DAY stop that never triggered expires at the close (`EXPIRED`); GTC and GTD stops stay.

Xetra does not say in what order stops triggered together enter, or whether a stop price already
passed triggers at once; the choices above are LimitForge's. Trailing stops and one-cancels-other
orders are not implemented.

## Iceberg orders

A limit order with a display quantity (`display:` in scenarios, MaxFloor 111 over FIX) shows only
its peak:

- The peak must be a whole number of lots and smaller than the order; market, IOC and FOK orders
  cannot be icebergs.
- Book depth, market data and `ahead` count only displayed quantity.
- In continuous trading an incoming order trades with the peak in time priority. When the peak
  is used up, a new peak is shown at the back of the queue at that price (event `PeakRefreshed`)
  and the incoming order carries on, so a large order alternates between the iceberg and the
  orders behind it. A FOK counts an iceberg's hidden quantity only if nothing stops matching at
  that price first: an order the FOK may not trade with (self-trade prevention) behind the
  iceberg would be reached before the refreshed peaks.
- An incoming iceberg trades its full quantity; whatever rests shows a fresh peak.
- An amend that keeps priority keeps the current peak (capped at the new remaining quantity);
  one that loses priority shows a fresh peak.
- Auctions, including indicative prices, use the full quantity. After an auction that trades,
  every resting iceberg (partly filled or not) shows a full peak and keeps its priority.

This is the refresh model of LSE, CME and Binance. Xetra T7 differs in one respect not modelled
here: an incoming order that exhausts a price level's visible quantity is matched against the
hidden quantity of all icebergs at that level pro rata.

## Background flow

A flow is a deliberately simple market, not a model of any real instrument. Ticks fall on a
fixed grid (start time + n × `every`), interleaved with the trading schedule; a phase change at
the same instant comes first. Each tick:

1. The mid moves by a uniform random number of ticks in [−volatility, +volatility] (never below
   spread + levels ticks).
2. The maker re-quotes `levels` bids from `mid − ⌊spread/2⌋` ticks downward and `levels` asks
   from `spread` ticks above the best bid upward, by cancel/replace (so quotes that only shrink
   keep priority, as for any participant). The side the mid moves towards is re-quoted last, so
   the maker never crosses itself. Quotes the price collar would reject are cancelled instead; a
   replace the venue rejects (for example over the maker's `maxOrderQty`) becomes a cancel and a
   new order, so no stale quote is left behind.
3. In continuous trading only, with probability `takers`, the taker sends an IOC limit order on a
   random side priced to reach the far level of the maker's quotes.

Every random number is drawn on every tick, so the sequence never depends on what happened in the
book; given the same commands at the same virtual times, a flow produces the same events. Flows
stop after the close. Maker quotes take part in auctions like any DAY order.

## Market data replay

A replay plays a recorded LOBSTER message file into one instrument instead of (or beside) a
seeded flow, so a test meets a real market's order flow, the same on every run. LOBSTER files are
built from Nasdaq TotalView-ITCH; each line is time (seconds after midnight, up to nanoseconds),
event type, order id, size, price × 10000 and direction (1 buy, −1 sell; for an execution, the
side of the resting order). Messages are applied on the virtual clock at their time plus the
replay's offset, on the replay's day only; at one instant they come after background flow.
Messages due before the venue's current time (a file that starts before the start time, or a
replay on a live server whose clock is already past them) are played at once, in file order, at
the current time: virtual time never goes back.

| Type | LOBSTER meaning | Replayed as |
|------|-----------------|-------------|
| 1 | submission of a new limit order | a DAY limit order from the replay's maker, ClOrdID `L<id>` |
| 2 | cancellation (partial deletion) | a replace to the smaller quantity, price unchanged (and not checked again against collars or bands), which keeps the order's place in the queue; all of it left: a cancel |
| 3 | deletion | a cancel |
| 4 | execution of a visible order | `trade` (default): an IOC limit order from the replay's taker, on the other side, at the execution price, for the executed size (at most what is left of the recorded order); `remove`: the size taken off the recorded order, with no trade |
| 5 | execution of a hidden order | skipped (`hiddenExecution`): it did not change the visible book |
| 6 | cross trade (auction) | skipped (`crossTrade`): the venue runs its own auctions |
| 7 | trading halt: price −1 halt, 1 resume, 0 quoting resumes | halts the instrument, or resumes it through a re-opening auction; 0 is skipped (`quotingResumes`) |

With `trade`, the execution meets the book as it is now, not as it was recorded: anything resting
ahead of the recorded order at that price, a test's own order included, trades first, and the
recorded order stays for its own later messages. That is how a passive order's queue position
plays out against real flow (the approach of ABIDES' market replay agent and of queue-position
models in backtesters). With `remove` the test's orders never trade with the replay's executions;
use it to watch the book move without being filled.

The replay does not react to the test: it never re-prices, re-sizes or withdraws its orders
because a test order traded, so liquidity a test order took is still taken when the recording
later executes or deletes that order. Messages that cannot be applied are skipped and counted by
reason, never an error:

- `unknownOrder`: the order was not entered by this replay (it rested before the file starts;
  LOBSTER's order book file is not read).
- `notEntered`: the order's own submission was skipped (for one of the reasons below).
- `orderGone`: the order was entered but is no longer working (a test's order or an execution
  took it, or the venue cancelled it).
- `duplicateOrder`: a submission with an order id the file already used.
- `rejected`: a message the venue refused (for example the maker or taker over a message rate,
  quantity or lot rule), or of size zero; nothing changed.
- `priceNotAccepted`: a submission or execution at a price off the tick or outside the collar.
- `notContinuous`: an execution while the instrument is not in continuous trading.
- `haltNotApplied`: a halt while not trading continuously or already halted, or a resumption while
  not halted or during a market-wide halt.
- `dayEnded`: messages still due when the day ends; a replay never carries over to the next day.

A cancellation or execution larger than what is left of the recorded order takes what is left and
is counted as clamped; an execution never trades past the recorded order. Replay participants are
ordinary participants: configure one under `participants` to give it limits. After its last
message (or, when the next trading day starts, with messages due after the close left) each replay emits a
`ReplayFinished` event with the number of messages, how many were applied, the skips by reason
and the clamped count.

## Volatility interruptions

From the same T7 Xetra document, §9.1 and §9.2 (the Single Volatility Interruption Model). Off
unless an instrument sets `dynamicRangePercent` and/or `staticRangePercent`.

- **Ranges.** The dynamic range is ± `dynamicRangePercent` around the last traded price
  (continuous or auction) ([last-sale eligible](#odd-lots-and-round-lots)). The static range is ± `staticRangePercent` around the last price
  determined in an auction or interruption today. Before the day's first trade or auction, both
  use the instrument's `reference`, which stands for the previous day's last price (Xetra's last
  traded price is not reset overnight, §9.1). Bounds are inclusive. A range with no reference
  price at all is not checked.
- **Continuous trading.** An incoming order (or a repriced amend) trades level by level until its
  next execution price would leave a range. The dynamic range stays centred on the last price
  before the order, until the order has matched as far as it can (§9.1). Then:
  - IOC: the remainder is cancelled (`OUTSIDE_PRICE_RANGE`). FOK: the whole order is cancelled
    (`OUTSIDE_PRICE_RANGE`) if it cannot fill inside the ranges. Neither interrupts trading (§9.2.1).
  - Any other order rests in the book, and the instrument enters `VOLATILITY_INTERRUPTION`: a call
    phase of `interruption` (default 2 minutes) with indications, ending in a price determination
    by the auction rules below (`AuctionCompleted` with auction `VOLATILITY`), then continuous
    trading. Unfilled market orders are cancelled at that point, as after a re-opening auction.
- **Auctions.** If an opening, closing or re-opening auction would price outside a range, it does
  not uncross: a volatility interruption extends its call phase, and the auction (same type)
  takes place at the end of it (§9.2.2). After an extended closing auction the instrument closes.
- **Extended interruption.** At the end of the call, the price determination takes place only if
  the price lies inside the static range. Otherwise the interruption is extended with no end
  time, until a `resume` (in Xetra, ended by hand under exchange rules). With no static range
  configured, the price determination always takes place.
- **Interaction with the schedule.** If the closing call starts during an interruption, the
  instrument switches to the closing call (§9.2.1). If the interruption was extending the opening
  auction, that auction never takes place, so its at-the-open orders are cancelled
  (`AUCTION_REMAINDER`); at-the-open orders are accepted until then, unless the venue's entry
  cutoff has passed ([Auction cutoffs](#auction-cutoffs)). While an interruption extends the
  closing auction past the scheduled close, the instrument still accepts orders, amends and
  cancels as in any call phase (IOC and FOK are rejected), except that at-the-close orders keep
  their cutoffs; background flow stops at the scheduled close. At one instant, expiries happen first, then
  phase changes, then the end of an interruption, then Limit Up-Limit Down checks, then background flow, then market data replay.
- Every interruption, and every extension, is a `VolatilityInterruption` event with the price that
  left the range, which range (`DYNAMIC` or `STATIC`), its reference price and bounds, and when
  the call ends (none once extended). Market data shows the phase as TradingSessionSubID 9.
- Self-trade prevention does not apply in the interruption's auction, as in any auction: an order
  stopped by a range before reaching its own firm's order may trade with it there.

Simplifications: no random end to the call; Xetra's price corridor for the price determination
at the end of an interruption is a separate parameter, for which LimitForge uses the static range;
the ACE model (expanding corridors), the implied reference price for closing auctions and
Xetra's per-instrument durations are not modelled.

## Auction price

From Deutsche Börse, *T7 Release 14.1 Market Model for the Trading Venue Xetra*, §8.1.1 (the
auction process) and §11.1.1 (the price rules) with the worked examples in §11.1.2:

1. The price with the **maximum executable volume**.
2. If several: the one with the **minimum surplus** (unmatched quantity at that price).
3. If several: if the surplus is on the buy side at all of them, the **highest**; if on the sell
   side at all of them, the **lowest**.
4. Otherwise the reference price decides. If the surplus is on the buy side at some prices and
   on the sell side at others, the range first narrows to the prices from the highest one with a
   buy surplus to the lowest one with a sell surplus ("the lowest limit with an ask surplus or the
   highest limit with a bid surplus is chosen", §11.1.1). Then: the **reference price** if it lies
   within the range; the highest price if the reference is at or above it; the lowest if at or
   below. If there is no surplus at any of the prices, the same applies to the whole range.
5. If only market orders can execute, the reference price.

Every tick is a candidate, not only order limits, so rule 4 can produce a price at which no order
was entered. LimitForge evaluates the book as price ranges (including the unbounded ranges above
the highest and below the lowest limit), which is exact and fast. `AuctionCompleted` events carry
the rule that decided, a sentence explaining it, and the full candidate table.
[AuctionClearingTest](../src/test/java/limitforge/core/AuctionClearingTest.java) checks each
worked example from the Xetra document.

Allocation: market orders first, then by price, then by time. Self-trade prevention does not apply
to auction executions.

**Indications** (`AuctionIndication`) are published whenever the indicative price, paired quantity,
surplus or reference price changes during a call phase — the content of Nasdaq's Net Order
Imbalance Indicator (paired shares, imbalance shares and side, reference price; *Nasdaq
TotalView-ITCH 5.0*, §1.6), without NOII's fixed 10-second/1-second cadence.

## Auction cutoffs

US listing markets stop taking auction-only orders some minutes before their auctions, and stop
letting them be cancelled, so the published imbalance means something. The venue's `cutoffs`
set this, each as a time before the auction (the schedule's open or close, so an early close
moves them too):

| | Market-on-open | Limit-on-open | On-open cancel | Market-on-close | Limit-on-close | On-close cancel |
| --- | --- | --- | --- | --- | --- | --- |
| `NYSE` (Rule 7.35B(f), 7.35A) | — | — | — | 10 min | 10 min | 10 min |
| `NASDAQ` (Rule 4702(b)) | 2 min | 2 min | 5 min | 5 min | 2 min | 10 min |
| `CBOE` (BZX Rule 11.23) | 2 min | 2 min | 2 min | 5 min | 1 min | 5 min |

- From its entry cutoff a new at-the-open or at-the-close order (market or limit) is rejected
  with `TOO_LATE` (FIX OrdRejReason 4, too late to enter); the Text gives the cutoff and the
  auction time. Other orders are not affected.
- From the cancel cutoff a cancel or replace of a working at-the-open or at-the-close order is
  refused with `TOO_LATE` (FIX CxlRejReason 0, too late to cancel), a quantity decrease included:
  none of these markets allows one. The owner's mass cancel leaves such orders working; the
  venue's own cancels (cancel-on-disconnect, the operator's) still remove them.
- In the [pre-market session](#extended-hours) a regular-hours order waits for the opening
  auction, so the opening cutoffs apply to it as well: a new regular-hours market order is
  rejected from the market-on-open cutoff, and a held regular-hours order cannot be cancelled or
  replaced from the on-open cancel cutoff (Cboe BZX 11.23(b); Nasdaq Rule 4752 suspends cancels
  and modifies of Market Hours orders from 9:25). Regular-hours limit orders are still accepted,
  and orders eligible for extended hours are not affected.
- A lock lasts until the auction takes place. If a volatility interruption or a halt extends the
  opening or closing auction, at-the-open or at-the-close orders stay locked and new ones stay
  rejected, for as long as it lasts (Cboe: "until the Opening Auction has concluded").
- `GET /state` shows today's cutoff times.
- For a US-style day put the closing auction at the close of continuous trading
  (`closingCall` = `close`, for example both 16:00): auction-only orders then wait, hidden, until
  the closing auction itself.

Simplifications: NYSE accepts MOC and LOC orders after 3:50 on the side opposite a published
significant imbalance, and Arca those that reduce the imbalance; Nasdaq accepts late LOC orders
between 3:55 and 3:58, re-priced to its reference price, and allows cancels to correct a
"legitimate error" until 3:58; Nasdaq answers a full cancel in the late period with Cancel
Pending (cancelled after the cross), and accepts late limit-on-open orders between 9:28 and
9:29:30; Cboe has late-limit-on-close orders, lets a held regular-hours limit order be modified
(not cancelled) after 9:28, and lets auction orders be cancelled when a stock is halted between
3:50 and 4:00 for its volatility closing auction. None of this is modelled. The owner's mass
cancel does not say that some orders stayed working: its report counts only the orders it
cancelled. Imbalance-only orders do not exist here.

## Price protection

US listing markets protect clients from orders that would trade far from the market: a market
order's *collar* cancels the part that would trade too far from the best price on arrival, and
*limit order price protection* rejects a limit order priced too far through the best contra
price. On this single venue the national best bid and offer is the venue's own displayed best
bid and offer. The venue's `priceProtection` sets both:

| | Market collar | Limit order protection |
| --- | --- | --- |
| `NASDAQ` (Rules 4703(d), 4757(c)) | greater of $0.25 or 5% | more than the greater of $0.50 or 10%; every session |
| `NYSE` (Rule 7.31(a)(2)(B)) | — (see below) | at or beyond the greater of $0.15 or 10% / 5% / 3%; regular hours |
| `CBOE` (BZX Rule 11.9(a)(2)) | greater of $0.50 or 5% | — (an optional user risk setting there) |

- **Market collar.** When a market order arrives in continuous trading (a triggered stop order
  when it triggers), its collar is set from the quoted contra price (or, with only odd lots or
  hidden orders on that side, the best of those): a buy may trade up to the best offer plus the collar
  distance (rounded down to the tick), a sell down to the best bid minus it (rounded up). The
  order trades through the book up to that price; the rest is cancelled at once, `MARKET_COLLAR`
  (FIX ExecType 4, OrdStatus 4, Text `MARKET_COLLAR`), never rested. A
  fill-or-kill market order that cannot fill inside its collar is cancelled whole with the same
  reason. The collar is fixed at arrival: it does not move as the order trades. It is the order's
  own limit, so a Limit Up-Limit Down band or a price range the order reaches first still decides
  (`PRICE_BAND`, or a volatility interruption). Market orders in call phases (auctions) have no
  collar. Midpoint pegs are not market orders.
- **Limit order price protection.** A new limit order, or a replace to a new price, is rejected
  `PRICE_PROTECTION` (FIX OrdRejReason 99 with Text; an OrderCancelReject for a replace) when it is
  priced beyond the best offer (for a buy) or bid (for a sell) by more than the distance; with
  `NYSE`, at or beyond it. The Text gives the reference, the distance and the highest (lowest)
  price on the tick grid still accepted, for example `Buy price 58.31 is more than 5.30 (the greater of 10% and 0.50) above
  the best offer 53.00: limit order price protection allows up to 58.30`. It is checked in
  continuous trading and, for `NASDAQ`, in the pre-market and post-market sessions; never in call
  phases or halts, nor for at-the-open, at-the-close, stop limit or midpoint peg orders (the crosses
  and pegs are excluded at Nasdaq). With no contra price `NASDAQ` skips the check; `NYSE` measures
  from the last last-sale eligible trade (regular hours, a round lot or more), else the previous close. `NYSE`'s percentage is 10% up to
  $25.00, 5% up to $50.00 and 3% above, by the reference price it measures from. Orders entered
  before regular hours (in the opening call or the pre-market) are not checked when the market
  opens, as NYSE exempts limit orders entered before the Core session in auction-eligible stocks.
- Custom bands: `priceProtection: {marketCollar: {percent: 5, minimum: "0.25"}, limitProtection:
  {percent: 10, minimum: "0.50"}}`. Either band may be `tiered` (10/5/3% instead of `percent`);
  the limit protection also takes `atThreshold`, `lastSaleFallback` and `regularHoursOnly`.
  `GET /state` shows the bands.
- Background flow never sends an order or quote the protection would reject.

Simplifications: NYSE's own market order collar (Rule 7.31(a)(1)(B), Trading Collars) does not
cancel: the order is held, undisplayed, one tick inside the collar until liquidity appears there
or the collar is recalculated from the next last sale; NYSE also rejects market orders when there
is no contra-side quote. Neither is modelled, so `NYSE` has no market collar. Nasdaq's limit order
protection takes the threshold from the NBBO across all markets and, after the 2026 change, skips
the check with a zero bid; Cboe's crossed-market limit (5¢ or 0.5% through a crossed protected
quote) has no meaning on one venue. Exchanges report these with their own codes (Nasdaq cancel
reason `K`, NYSE `Rxxx` Text codes); here the reasons are the codes above.

## Pre-trade risk controls

US equity exchanges offer members optional pre-trade risk settings and a kill switch (Nasdaq
Equity 6 Sections 3 and 5, Cboe BZX Rule 11.13 Interpretation .01, NYSE Rule 7.19). A
participant's `risk` settings here:

- **Maximum order notional** (`maxOrderNotional`): an order whose limit price (for an order without
  one, the last last-sale eligible trade, else the reference price) times quantity is over it is rejected
  `EXCEEDS_MAX_NOTIONAL` (FIX OrdRejReason 3), and so is a replace that would take it there. An
  order already over it (one without a limit, after the last trade moved up) may still be replaced
  to a smaller notional.
- **Credit limit** (`creditLimit`): the participant's exposure is the notional of its working
  orders (booked price times leaves quantity; orders without a price, such as market orders, count
  nothing) plus everything it executed today, buys and sells alike, at the trade prices (busts and
  corrections do not change it). A new order, or a replace that adds notional, that would take the
  exposure over the limit is rejected `CREDIT_LIMIT` (OrdRejReason 3; an OrderCancelReject for a
  replace). The check values an order where it would be booked: at its limit, or inside a Limit
  Up-Limit Down band or a tick above the bid under the short sale price test if it would be re-priced
  there, and a midpoint peg where it would be pegged now (its limit if there is no midpoint). A sell
  that meets the book at once (in continuous trading, not one waiting off the book such as a
  market-on-close order or a regular-hours order in an extended-hours session, and not post-only)
  is valued at the best bid instead when that is higher, since it would trade there. If the exposure goes over the limit anyway (a
  market order's executions, a sell executed in an auction above its limit, a peg that moved up with
  the midpoint, an order re-priced by the venue), the participant is blocked at that event: at the
  end of the operation, or of the auction or other scheduled event within a time advance (a
  `ParticipantBlocked` event with reason `CREDIT_LIMIT`, the exposure and the limit), and with
  `cancelOnBreach` its working orders are cancelled (`RISK_LIMIT`, FIX ExecType 4 with that Text),
  except auction-only orders past their cancel cutoff, which still go into their auction (as at
  Nasdaq). Executions count from zero each trading day; open orders carry over; a block stays until
  `unblock`, and unblocking while the exposure is still over the limit blocks again at once (Cboe:
  raise the limit instead). A participant already blocked by the kill switch whose exposure goes
  over the limit gets a second `ParticipantBlocked`, with reason `CREDIT_LIMIT`; one `unblock` lifts
  the block whatever its reason.
- **Duplicates** (`maxDuplicates`, `duplicateWindow`): as NYSE counts them, an order with the same
  symbol, side, order type, limit and stop prices and quantity as the participant's previous order
  on that side (so an order on another symbol in between starts a new run), within the
  window (default one second) of it, is a duplicate; after `maxDuplicates` of them in a row, the
  next are rejected `DUPLICATE_ORDER` until a different order, or a pause longer than the window,
  starts a new run. Rejected duplicates count too.
- **Restricted symbols** (`restrictedSymbols`): orders in them are rejected `RESTRICTED_SYMBOL`.
- **Kill switch** (`block` / `unblock` steps, also through `POST /steps`; an unknown participant is
  an error unless participants register automatically): new orders and replaces
  from a blocked participant are rejected `BLOCKED`; cancels and mass cancels are still accepted.
  `block: {by: ALGO, cancel: true}` also cancels its working orders (`KILL_SWITCH`), except
  auction-only orders past their cancel cutoff.
- `GET /state` lists blocked participants with the reason and their exposure.

Simplifications: the exchanges measure several credit figures (executed only, open plus executed,
net as well as gross; Nasdaq and NYSE per MPID, Cboe also per risk group) and alert at 50% to 90% of
a limit; here there is one gross figure per participant, and no alerts. Nasdaq's duplicate check is
time-based without saying which fields count; Cboe's has no time window. Settings such as maximum
open orders, percentage of average daily volume, order type restrictions and locate requirements
are not modelled; the message throttle and limit order price protection are elsewhere
(`maxMessagesPerSecond`, [Price protection](#price-protection)). The kill switch is a venue
operation here, not a FIX message (Nasdaq uses a proprietary PurgeRequest, Cboe a Purge Port).

## Odd lots and round lots

US exchanges accept orders of any size; the round lot decides only what is quoted. An instrument's
`roundLot` (a number of shares, a multiple of the lot size; by default the lot size, which changes
nothing) is its quote unit,
and `roundLot: US` assigns the Reg NMS Rule 600(b)(93) tier from the reference price: 100 shares
up to $250.00, 40 up to $1,000.00, 10 up to $10,000.00, 1 above (100 without a reference price,
as for a new stock). Less than a round lot is an odd lot; more, but not a whole number of round
lots, a mixed lot.

- Odd and mixed lots are accepted, displayed in the depth (`book`, market data levels) and trade
  in price-time priority like any other order (NYSE Rule 7.38(b), Nasdaq Rule 4757).
- The quote is built as Nasdaq Rule 4756(c)(2) and NYSE Rule 7.36(b) build the one sent to the
  SIP: at the least aggressive price at which the displayed interest at and better than it adds up
  to a round lot, with that interest rounded down to whole round lots. Bids of 25 at 50.00, 25 at
  49.99 and 60 at 49.98 are quoted as 100 at 49.98; with less than a round lot displayed in all,
  that side has no quote. `BookTop` events and the `quote` in `GET /book/{symbol}` show this
  quote; the depth (`bids`/`asks` there, and FIX market data levels) shows every displayed level,
  odd lots included, as Nasdaq TotalView does.
- On this single venue the quote is the national best bid and offer, so everything that goes by
  the NBBO uses it: midpoint pegs peg to its midpoint (and so trade with odd lots priced inside
  it), the short sale price test keeps short sales above its bid (a short sale may still trade
  with odd lots bid above that, as it is above the national best bid), Limit Up-Limit Down limit
  states, market order collars and limit order price protection. A market collar with only odd
  lots on the other side measures from the best of them. An order the venue moves (a short sale
  following the bid down, an order following a band) that then crosses displayed odd lots trades
  with them, best price first, before any midpoint peg moves to the new quotes.
- An odd-lot trade (less than a round lot) is reported with sale condition I on the consolidated
  tape, which updates volume only (CTS and UTP sale condition matrices). Here, like an
  extended-hours trade, it counts in volume, trade count and VWAP, but it is not the last price,
  high or low, sets no reference price for auctions, price ranges or the Limit Up-Limit Down
  five-minute mean (the LULD Plan's Eligible Reported Transactions update the last sale), does not
  trigger stop orders, and does not start the short sale price test (the SEC's Rule 201 FAQ 1.1:
  last-sale eligible prices). A mixed lot (150 with a round lot of 100) is one regular print. An
  auction is one print of all it executes: of less than a round lot, it sets no official open or
  close (as NYSE Rule 123C and Cboe Rule 11.23 have it; Nasdaq would take it) and no Limit
  Up-Limit Down reference, and the next day's previous close is the last last-sale eligible trade.
  Trades carry no odd-lot flag: as on Nasdaq's ITCH feed, a client compares the
  size with the round lot (FIX 4.4 TradeCondition has no odd-lot value). For an auction's trades
  (those with an `auction` type) the size to compare is the auction's volume in its
  `AuctionCompleted` event, not each trade's: an auction of 150 reported as three trades of 50 is
  one regular print. A bust that leaves less than a round lot of an auction standing does not
  make the rest an odd lot. After an opening auction of less than a round lot the day has no
  official open (there is no fallback to the first regular trade); the high, low and last come
  from the trades that follow.

A *last-sale eligible* trade, wherever these rules speak of the last trade or a trade's price, is
one in regular trading hours of at least a round lot (an auction: at least a round lot in all).

Simplifications: the tier is assigned once from the reference price, where the rule takes the
average closing price of March or September and reassigns it on the first business day of May and
November. Order types the exchanges require to display at least a round lot (NYSE ALO, Primary
Pegged, minimum trade size) and the round-lots-only flag some symbols carry are not modelled; an
iceberg's peak need not be a round lot. The $0.005 tick for tick-constrained stocks
(Rule 612(b)(2)) is not modelled either: its compliance date was postponed to November 2027.
The odd-lot information the SIPs publish (best odd-lot order) is in the depth, not a separate feed.

## Self-trade prevention

Self-trade prevention applies when the **incoming** order's mode is not `NONE` and the resting
order belongs to the same `stpGroup` (by default each participant is its own group). The mode
comes from the order, else the participant, else the venue (`venue.stp`, default `NONE`) — so
putting participants in one group has no effect until a mode is set. Continuous trading only. As
on Binance Spot and Coinbase Exchange, the incoming order's mode decides:

| Mode | Effect | Binance | Coinbase |
| --- | --- | --- | --- |
| `CANCEL_TAKER` | cancel the incoming order's remainder | `EXPIRE_TAKER` | `cn` |
| `CANCEL_MAKER` | cancel the resting order, keep matching | `EXPIRE_MAKER` | `co` |
| `CANCEL_BOTH` | cancel both | `EXPIRE_BOTH` | `cb` |

Decrement modes (Binance `DECREMENT`, Coinbase's default `dc`) are not implemented.

## Cancel and replace

- Reducing quantity keeps time priority; increasing quantity or changing price loses it
  (as in Binance's keep-priority amend; other venues' rules were not checked).
- Replacing to a quantity at or below the filled quantity completes the order: `ExecType=Replaced`,
  `OrdStatus=Filled`, `OrderQty=CumQty` (FIX 4.4 order state change matrices, scenario C.3.b).
- Cancel and replace requests are throttled first (`THROTTLED`). Cancelling or replacing a finished order is rejected `TOO_LATE`; an unknown order `UNKNOWN_ORDER`.
  Market orders cannot be replaced.

## Mass quotes

A market maker keeps at most one quote per instrument and side, and sets them many at a time with
a mass quote (FIX MassQuote; the `quote` step). The rules follow Eurex/Xetra T7 (Functional
Reference 5.1–5.4), with the reject handling of CME and Cboe:

- Each entry names an instrument and a bid and/or an offer (price and size). The two sides are
  independent: a side the entry does not name stays as it is, and a fill on one side leaves the
  other alone (T7: buy and sell quotes are "independent orders").
- A quote side is a day limit order whose client order id is `<quoteId>:<entryId>:B` (or `:S`;
  over FIX the entry id includes the quote set: `<QuoteID>:<QuoteSetID>:<QuoteEntryID>:B`). It is
  shown in market data and matched like any order, and it can trade on arrival.
- A new quote on a side replaces the previous one. The size is the new open quantity, whatever
  has traded or been busted (T7's quote entry mode); maximum order quantity and notional apply to
  that size, not to what the quote traded earlier in the day. The quote keeps its time priority
  if the price is the same and the size is not more than what is left; otherwise it goes to the
  back of the queue.
- Size 0 withdraws the side. A size without a price above zero, a price without a size, a negative
  size, or a bid at or above the offer in the same entry (`CROSSED_QUOTE`, as T7 rejects a crossed
  double-sided quote) rejects the entry.
- When an entry moves both sides, the side moving away goes first: a bid raised to or above the
  current offer waits until the offer has moved, so the common "move the whole quote up" is not a
  self-trade. A side that would still trade with the participant's own quote on the other side
  (now, or in the opening auction when both wait for it) withdraws that quote first, as a
  self-trade (T7 5.4.8), once the venue has accepted the side: a side it refuses leaves the other
  alone. Trading with the participant's other orders follows its self-trade prevention.
- An entry the venue refuses (an unknown symbol, off the tick, outside a price band, over a risk
  limit, a reused quote id …) is rejected with the order reject's code, and the participant's
  quotes in that instrument on the sides the entry named are withdrawn, so a client never keeps a
  quote it thinks it replaced (CME rejects the entry and cancels the resting quote; Cboe cancels a
  quote whose modification is rejected). The other entries go ahead. A quote past its cancel
  cutoff (an auction-only cutoff, or a regular-hours quote held before the open past the opening
  cutoff) is not withdrawn, as an order could not be cancelled then, unless the rejected entry
  has just placed it; nor does `cancelQuotes` withdraw it.
- Each mass quote ends with a `QuoteAcknowledged` event listing every entry's result. The
  acceptance, replacement and withdrawal of the quote sides it asked for are not reported order by
  order (no ExecutionReports); fills, and quotes removed for any other reason (self-trade
  prevention, the end of the day, a risk limit, the kill switch), are.
- `cancelQuotes` (FIX QuoteCancel) withdraws the participant's quotes, in some instruments or all,
  except those past their cancel cutoff.
  Quotes are withdrawn when their session disconnects even if cancel-on-disconnect is turned off
  for orders (T7 deletes a session's quotes when it disconnects; Cboe requires cancel-on-disconnect
  on quoting ports).
- Quotes count towards the message throttle, risk limits and positions like orders: each side
  set is one order, replace or cancel.

Simplifications: entries are applied one after another, each side matching as it is set (T7 first
places every quote in the request, then matches); there is no quote deactivation, no minimum size
or maximum spread obligations, and quotes are allowed whenever orders are, including call phases.

### Market maker protection

A participant with `quoteProtection` has its quotes pulled when they trade too much too fast, as
T7's market maker protection (Functional Reference 5.6), Cboe's rate-based risk limits, Nasdaq's
"Rapid Fire" and CME's Mass Quote Protection do:

- Counts are kept per participant and instrument, over the fills of its quotes in the `window`
  up to the latest one (T7: "a time window before the last trade"): `volume` (quantity traded),
  `fills` (number of fills) and `percent` (each fill's quantity as a percentage of the size last
  quoted on that side, rounded, added up: T7's percentage). A limit is passed when a count goes
  over it; a limit left out (or 0) is not checked.
- Fills of plain orders do not count, nor auction fills (T7 leaves out auction trades), nor
  trades between the participant's own orders and quotes (Cboe: "Trades that occur with the same
  EFID on both sides are not counted"). A quote side that trades on arrival counts.
- The fill that passes a limit completes (Cboe: fills that push past a limit are completed).
  Once the incoming order has finished matching, the venue reports `QuoteProtectionTriggered`
  with the limit passed, withdraws the participant's quotes in that instrument (reason
  `QUOTE_PROTECTION`, reported as ExecutionReports like any quote the venue removes) and starts
  the counts again from zero (T7). A mass quote whose own fills trip it sets nothing more in that
  instrument: the entry is rejected with `QUOTE_PROTECTION`.
- Until it is reset, new quote entries in that instrument are rejected with `QUOTE_PROTECTION`
  (FIX QuoteEntryRejectReason 3, "exceeds limit"); orders and quotes in other instruments are not
  affected. A mass quote with `reset: true` (FIX MMProtectionReset 9773=Y, as at CME) lifts the
  protection in every instrument before its entries are set, and the venue reports
  `QuoteProtectionReset`. A new trading day lifts it too.

Simplifications: no delta or vega counts (options), limits per participant rather than per
session or business unit, quotes withdrawn rather than deactivated (T7 keeps deactivated quotes
to reactivate them), and no exchange-wide minimum window or fill percentage (CME).

## Short sales

Sells may be marked short (`short: true`, FIX Side 5) or short exempt (`short: exempt`, Side 6),
as US Regulation SHO requires; an unmarked sell is a long sale. Only sells can be marked
(`INVALID_SIDE`). A participant's position check applies to long sales only: a short sale is the
broker's to locate, so it is neither checked nor held against the position.

**The short sale price test** (Rule 201) starts when a trade ([last-sale eligible](#odd-lots-and-round-lots)), in continuous trading or an
auction, is at least 10% below the previous close: the previous day's closing price (the
closing auction price, else the last last-sale eligible trade), and on the first day the instrument's reference
price. It can also be started by the operator (`restrictShortSales: XYZ`), as the listing
market would. It applies for the rest of that day and the whole next trading day
(`ShortSaleRestricted`, with the day it holds through; `/state` shows `shortSaleRestricted`).
A further trigger on the next day extends it by a day. Busts and corrections neither start nor
lift it. It starts once the incoming order or auction that made the triggering trade is done, so
the rest of that order and that auction are not affected. FIX 4.4 has no field for it, so FIX
sessions are not told; `/state` and the event log show it.

While it applies, a short sale (not exempt) may not trade at or below the best bid. The best bid
is the quoted one, as Rule 201's national best bid is (displayed, and with a round lot set the
round-lot quote): hidden bids above it (hidden limit orders and midpoint pegs) and odd lots
above it are not a floor. A short sale may trade with them, above the
best bid, on arrival or when it is re-priced down to them (after midpoint pegs have followed
the new quotes, so never at a midpoint that no longer holds), and no re-priced offer shows where
they are. Following Nasdaq's handling:

- A limit short sale priced at or below the best bid rests on the first tick above it instead
  (`OrderRepriced`; FIX ExecType D, ExecRestatementReason 3). As the bid falls, the order follows
  it down, always one tick above, until it is back at its own limit. With no bid at all it stays
  where it is. Each move is a new price, so a new place in the queue. An amend to a price at or
  below the bid is accepted one tick above it; an amend that restates the price the venue gave
  it (as FIX clients resend Price) keeps its own limit. A post-only short sale is judged at the
  price asked for, new or amended: at or below the bid it is refused (`WOULD_TAKE_LIQUIDITY`).
- In a call phase (auction, halt, volatility interruption) the bid is the one when continuous
  trading last stopped: short sales are kept one tick above it, so they cannot trade in an
  auction that uncrosses at or below it.
- An IOC or FOK short sale priced at or below the best bid may trade only with bids above it
  (odd lots or hidden bids): if there are any, it is re-priced one tick above the best bid
  (`OrderRepriced`) and trades with them at their prices, the rest cancelled as usual; if there are
  none, it is cancelled without trading (`SHORT_SALE_PRICE_TEST`).
- A market short sale is refused (`SHORT_SALE_PRICE_TEST`): there is no limit to re-price. One
  already waiting for an auction when the test starts (in the book, or a market-on-close order
  held for the closing call) is cancelled, as is a stop market short sale when it triggers.
  (Nasdaq re-prices market short sales instead.)
- A re-priced short sale that is the best offer moves the midpoint, and the buy pegs with it; a
  buy peg that reaches the short sale trades with it, and both settle within the same update. A
  peg trade that starts the test starts it in the same update. A midpoint peg follows the midpoint,
  not the bid, so one marked short is refused while the test applies, and a working one is
  cancelled when it starts (`SHORT_SALE_PRICE_TEST`); short exempt pegs are not affected.
  (Nasdaq accepts short midpoint pegs; this keeps the test's rule simple: a short sale under the
  test never takes liquidity.)
- When the test no longer applies, re-priced orders go back to their own limit at the start of
  the day. If the day starts in continuous trading, one whose limit reaches the bid trades then,
  as an amend to that price would.

The best bid is this venue's own; a real venue uses the national best bid across markets.

## Limit Up-Limit Down

US price bands from the LULD Plan (Sections V–VII and Appendix A) and Nasdaq Rule 4120. Off
unless an instrument sets `luld: 1` or `luld: 2` (the Plan's Tier 1 and Tier 2 NMS stocks).

- **Bands.** In continuous trading nothing trades outside the bands around the reference price.
  The percentage depends on the tier and on the previous close (fixed for the day, as Appendix A
  says; on the first day the instrument's `reference`): above $3.00, 5% for Tier 1 and 10% for
  Tier 2; from $0.75 to $3.00, 20%; below $0.75, the lesser of $0.15 and 75%. In the last 25
  minutes before the closing call (3:35 to 4:00 p.m. on the default schedule), Tier 1 bands and
  Tier 2 ones at $3.00 or less are doubled; nothing doubles at the open (18th Amendment). Bands
  are rounded to the nearest tick, half up; the lower band is at least one tick. Every new band
  is a `PriceBand` event with the reference price; the bands are in `SecurityStatus` (below) and,
  with the limit state, in `GET /state` (`priceBand`).
- **Reference price.** When continuous trading starts it is the auction price just determined
  (the opening, or a reopening), else the band that paused trading, else the reference price
  before, else the previous close; with none of these, the first trade. The auction print counts
  as a trade. Then it is the mean of the last-sale eligible trades of the last five minutes (each
  counts once, whatever its size; odd lots do not count), rounded to the tick, once that is 1% or more away from it, but no sooner
  than 30 seconds after the last change. A trade leaving the five-minute window can move it too.
  In a limit state it does not change; leaving one, it moves to the five-minute mean at once.
- **Orders.** As at Nasdaq, a limit order (displayed or hidden) priced through a band rests at
  the band instead (`OrderRepriced`, FIX ExecType D, ExecRestatementReason 3), with a new time
  priority, and follows the band towards its own limit each time the band moves; moved back far
  enough, it trades with what it reaches, as a new order at that price would. An amend through a
  band is accepted at the band. A post-only order is judged at the price asked for, as under the
  short sale price test, and does not move back to a price where it would trade. A short sale
  under the price test rests at the higher of the lower band and one tick above the bid; with no
  bid, one the test held stays where it is, while one held only by the band follows it. An amend
  that changes only the limit of an order held at the band keeps its time priority, since its
  working price does not change. A
  midpoint peg is held inside the bands (a buy peg at most the upper band). Market orders and
  IOC and FOK orders trade up to the band; what cannot trade inside it is cancelled
  (`PRICE_BAND`), as at NYSE and Cboe (Nasdaq posts a market order's remainder at the band
  instead). A FOK that could fill only beyond the band is cancelled whole (`PRICE_BAND`). Bids
  below the lower band and offers above the upper band may rest; they cannot trade until the
  bands reach them.
- **Limit state.** When the quoted offer is at the lower band, the symbol is limit down;
  when the quoted bid is at the upper band, limit up (`LimitStateChanged`, with the time
  trading pauses unless it leaves). Trading goes on at the band. Once the quote at the band is
  executed or cancelled, the state ends (`NORMAL`).
- **Trading pause.** Still in a limit state after 15 seconds, the symbol pauses for five minutes:
  a `VolatilityInterruption` with range `LULD`, a call phase like the interruptions above, ending
  in a reopening auction. Midpoint pegs and post-only orders are cancelled, as at any call phase.
  There are no bands in a call phase, so orders the bands moved work at their own limits in the
  auction. The auction must be inside the collars (Nasdaq Rule 4120(c)(10)): for a limit down,
  from the lower band less 5% (less $0.15 at $3.00 or less) to the upper band; for a limit up,
  from the lower band to the upper band plus as much. If its price is outside them, the pause is
  extended by five minutes and the collar on that side widened by the same step, again and again
  (a new `VolatilityInterruption`, its price the auction price, and a new `SecurityStatus` with
  the new end). There is no reopening in the last 10 minutes before the closing call (after 3:50
  p.m. on the default schedule, as the Plan's 12th Amendment has it): a pause or extension that
  would end then lasts until the closing call, which takes over as for any interruption. When
  continuous trading starts again, the new bands are set before the phase change, so its
  `SecurityStatus` already carries them; the `PriceBand` event follows the `PhaseChanged`. At one
  instant, these checks come after the end of an interruption and before background flow.
- **Outside continuous trading** there are no bands: in auctions, halts and pauses orders work at
  their own limits, and a limit state ends when continuous trading does.

Simplifications: the bands are this venue's own, from its own trades and quotes, where the Plan's
come from the consolidated tape and the national best bid and offer; no straddle state; no
tripled bands after a failed reopening; reopening after a regulatory halt uses the halt's auction
price rather than the five-minute rule, and with no opening price the previous close is the
reference at once (the Plan waits five minutes and takes their mean); each start of continuous
trading begins a new five-minute window; a pause is extended only for an auction price outside
the collars (Nasdaq also counts unexecuted market orders as an imbalance); busted and corrected
trades stay in the five-minute mean at their original price; leveraged ETP multipliers and the overnight bands
(Section VIII, from December 2026) are not modelled. A limit state ends when the quote leaves the
band, which here happens only by execution or cancellation, as the Plan requires.

## Market-wide circuit breakers

US market-wide circuit breakers (NYSE Rule 7.12, Nasdaq Rule 4121, Cboe BZX Rule 11.30, as
amended in 2026): a large fall of the S&P 500 halts trading in every stock. Off unless the venue names an instrument to stand in for the index
(`venue.circuitBreaker.index`); the operator can halt the market in any case (`marketWideHalt`).

- **Levels.** The index instrument's lowest trade of the day in regular trading hours (the
  opening auction and continuous trading, not the closing auction) is compared with its previous
  close (on the first day, its `reference`). A decline of 7% is Level 1, 13% Level 2, 20%
  Level 3, reached at a decline of exactly that much or more; the trigger values are not rounded
  (the rules give none, and the SIP publishes them with six decimals). The check runs after each
  change to the index instrument's book, so a trade that reaches a level halts the market as soon
  as the order or auction that made it is done (the SIP checks each one-second index value).
- **Level 1 and 2** halt for 15 minutes, but only up to and including 3:25 p.m.: 35 minutes
  before the closing call on this venue's schedule, the end of continuous trading. An early close
  day moves the cutoff with the closing call: the rules give 12:25 p.m. when regular trading ends
  at 1:00 p.m., and here `earlyCloses` sets the closing auction, so an early close at `"13:05"`
  (closing call from 13:00) has the cutoff at 12:25, and one at `"13:00"` at 12:20. Reached after
  the cutoff they halt nothing.
  The rule text says "up to and including"; the SEC's orders and the exchanges' FAQs say "before
  3:25 p.m.", so a client should not depend on the exact instant. Each level halts at most once a
  day, and every level is measured from the previous close: after a Level 1 halt, only a fall to
  13% halts again. A Level 2 halt during a Level 1 halt (by the operator) runs 15 minutes from then.
- **Level 3** halts for the rest of the day, at any time in regular trading hours (since December
  2026 the rules say trading resumes at 4:00 a.m. the next trading day; this venue has no early
  session, so the next day starts as usual). There is no closing auction: the instruments close as
  they are, and the last last-sale eligible trade of the day is the next day's previous close (the official closing
  price after a Level 3 halt is the last consolidated sale, per the NYSE and Cboe FAQs). Day orders expire at the close as usual; orders that crossed during the
  halt (GTC ones) stay crossed until the next opening auction, which also runs when the next day
  starts after the open (the instrument opens through it at the start instead of going straight
  into continuous trading). No indicative price is published during a Level 3 halt, since no
  auction follows.
- **The halt.** A `MarketWideHalt` event (level, index, price, previous close, end; no symbol)
  comes first, then each trading instrument's phase changes to `HALTED`: in continuous trading,
  in a volatility interruption or a Limit Up-Limit Down pause (whose auction gives way to the
  re-opening after the halt), or before its opening auction if the opening print itself
  triggered the halt (it still accepts at-the-open orders then, as NYSE accepts MOO and LOO
  orders during a halt, unless the venue's [auction cutoffs](#auction-cutoffs) say otherwise). Orders are accepted and collect for the re-opening, as in any halt;
  midpoint pegs and post-only orders are cancelled as at any call phase. The operator cannot
  resume an instrument during the halt; one the operator had halted before stays halted
  afterwards, until resumed.
- **Resuming.** After 15 minutes every instrument the halt stopped re-opens through an auction
  (the opening auction for one that had not opened), with price ranges and Limit Up-Limit Down
  bands working as after any re-opening. If a re-opening trade of the index reaches the next
  level, the instruments not yet re-opened stay halted, while those listed before the index have
  re-opened already (and halt again). A Level 1 or 2 halt starts by the cutoff and so always ends
  before the closing call. A Limit Up-Limit Down pause the halt interrupted leaves its band as the
  reference if the re-opening does not trade, as the pause's own reopening would.
- **Operator.** `marketWideHalt: 1|2|3` halts the market as that level would, without the index
  falling, under the same rules: only in continuous trading hours, Level 1 and 2 only up to the
  cutoff, and not for a level already reached today (a scenario error otherwise).
- **Status.** SecurityStatus Text names the circuit breaker and the end of the halt (and says
  "the opening auction" for an instrument that has not opened); a halt that escalates (Level 2
  during Level 1, or Level 3) sends instruments already halted a new status with the new text.
  TradingSessionStatus becomes TradSesStatus 1 (halted) until trading resumes (Level 3: until the
  close); `GET /state` shows `marketWideHalt` with the level and end until then.

Simplifications: the index is one instrument of this venue, where the real trigger is the S&P 500
as calculated by S&P DJI and monitored by the SIP; a halt can follow the opening print itself
(the rules count declines "after 9:30 a.m."; in March 2020 the halt came at 9:30:01, before most
openings, and the re-opening auctions served as the open). All instruments re-open at once,
exactly 15 minutes later, with no collars: at Nasdaq (Rule 4121(d)) the re-opening must be within
5% of the last sale before the halt and is extended five minutes at a time otherwise, NYSE's DMM
auctions may start later, and other venues wait for the primary listing market. Orders are
handled as in any halt here; NYSE (Rule 7.18) also cancels resting non-displayed orders and
rejects incoming IOCs during a regulatory halt. After the halt Limit Up-Limit Down bands start
from the re-opening price, as Plan V(C)(2) says; without one, from the reference before (the Plan
takes the mean of the last five minutes' trades).

## Extended hours

US equity venues trade outside regular hours: Nasdaq, NYSE Arca and Cboe BZX run a pre-market
session from 4:00 a.m. to the 9:30 open and a post-market session from the close to 8:00 p.m.
(NYSE itself has none for its own listings). The venue's `preMarket` and `postMarket` times turn
them on; either may be left out. With them the day is:

| Time | Phase | What happens |
| --- | --- | --- |
| `start` … `preMarket` | `CLOSED` | Orders are rejected (`MARKET_CLOSED`). |
| `preMarket` … `open` | `PRE_MARKET` | Continuous trading for orders eligible for extended hours. Regular-hours orders are accepted and wait off the book. There is no opening call. |
| `open` | opening auction | Held regular-hours orders, on-open orders and resting extended-hours orders uncross together; then `CONTINUOUS` (Nasdaq Rule 4752: the cross covers "Open Eligible Interest", extended-hours orders included). |
| `open` … `close` | as without extended hours | |
| `close` … `postMarket` | `POST_MARKET` | After the closing auction: continuous trading for extended-hours orders. |
| `postMarket` | | Extended-hours DAY orders expire, and the market closes. |

- **Eligibility**: an order is eligible for extended hours (`extendedHours: true`, FIX below) or
  for regular hours only. Only limit orders can be eligible, and not at-the-open or at-the-close
  ones (`INVALID_TIME_IN_FORCE`). An eligible order trades in both sessions and in regular
  hours: NYSE Pillar can also name one session alone (early, late), LimitForge cannot.
- **Pre-market**: eligible orders trade with each other, IOC, FOK and post-only included
  (post-only orders, as always, are cancelled when a call phase starts: here the opening call at the open).
  Regular-hours orders, market orders among them, are accepted and held off the book with their
  time priority, invisible, until the opening auction (Nasdaq treats them as on-open orders,
  Cboe queues them for the open, Pillar accepts them "but not eligible to trade until the
  designated trading session begins"). A regular IOC, FOK or post-only order cannot trade now
  and is rejected (`TIF_NOT_ALLOWED_IN_PHASE`); at-the-open orders are accepted.
- **Post-market**: regular DAY orders have expired at the close, and new ones are rejected, as
  are regular market orders and GTD orders due today: regular trading is over for the day.
  Eligible orders that did not fill in the closing auction trade on. GTC orders and GTD orders
  for a later day, limit or stop, wait off the book until the next day's regular hours;
  at-the-close orders are rejected.
- **The end of the post-market session**: eligible DAY orders, and GTD orders due that day,
  expire; GTC orders carry over to the next day. The next day's pre-market session takes the
  extended-hours ones; regular-hours ones wait for the open.
- **Not in extended hours**: midpoint pegs (Nasdaq: "Pegging is available only during Regular
  Market Hours"), stop triggering (Cboe elects stops in regular hours only, off last-sale
  eligible trades), Limit Up-Limit Down bands and pauses (the Plan's bands apply in regular
  trading hours; the overnight bands of its 27th Amendment cover 9 p.m. to 4 a.m. only), market-wide
  circuit breakers (Nasdaq Rule 4121: a decline "between 9:30 a.m. EST and 4:00 p.m."), dynamic
  and static price ranges, background flow. A Level 3 halt closes the market for the rest of the
  day, post-market session included; the next day starts with the pre-market session.
- **Short sales**: a trade 10% below the previous close starts the price test only in regular
  hours (SEC Rule 201 FAQ 1.2), but once started the test applies in the extended sessions too,
  since quotes are disseminated then (FAQ 2.1): a short sale keeps one tick above the best bid of
  the session.
- **Statistics**: like a trade with sale condition T (Form T) on the consolidated tape, an
  extended-hours trade counts in volume, trade count and VWAP, not in the last price, high or
  low, and it is not the open or the close. It does not set the reference price of auctions and
  price ranges either: the next day starts from the closing auction price.
- **Crossed books**: extended-hours orders that crossed during a Level 3 halt (there is no closing
  auction) meet in a re-opening auction when the next pre-market session starts. Like the
  session's trades, it sets no reference price for the static price range or the price bands.
- **Level 3**: the venue-wide session closes at the close too (TradingSessionStatus 3 closed),
  with no post-market session.

Simplifications: no order entry before the pre-market session (Cboe accepts orders from 2:30
a.m. and queues them); no indicative prices for the opening auction during the pre-market
session (Nasdaq publishes them from 9:28); regular-hours GTC orders are kept, where the US
venues cancel GTC orders at the close (Cboe treats GTC as DAY); the operator cannot halt an
instrument during an extended-hours session (`halt` is for continuous trading in regular hours,
while listing markets also halt in the pre-market for pending news); no Nasdaq Extended Trading
Close and no overnight session.

## Trade busts

The venue can cancel a trade after the fact, as exchanges do for erroneous trades (`bust` step,
or `Venue.bust(tradeId)`). Trade ids are shown on every `TRADE` line, in SecondaryExecID (FIX
4.4) and in each fill's ExecID (both FIX versions).

- Both participants' positions are restored, and the instrument's volume, trade count, VWAP,
  high, low and last price are recomputed without the trade.
- The busted quantity is **not** put back on the book. Each order's CumQty and AvgPx drop, its
  LeavesQty stays, and an order that was done (filled, cancelled, expired) stays done with its
  status. A working order goes back to New if nothing else is filled. The order view shows the
  busted quantity as `bustedQty`. A later amend counts it as used:
  `leaves = new quantity − cum − busted`. An amend that leaves nothing open ends the order: Filled
  if the new quantity is at or below the filled quantity (the usual rule below), otherwise
  Cancelled with the quantity asked for, because busted quantity, not fills, used it up.
- So the FIX invariant `OrderQty = CumQty + LeavesQty` does not hold after a bust. Clients that
  derive LeavesQty from CumQty, or assume CumQty only grows, get it wrong. Those are the bugs this
  feature tests for.
- Busts are allowed in any phase, also after the close, and each trade only once. They do not
  rewind anything else: auction and opening prices, price range references and stops that the
  trade triggered all stay.
- Events: `TradeBusted` (public) and `FillBusted` (one per side, for the order's owner).
- Market data: the statistics entries (high, low, VWAP, volume) change. Incremental subscribers
  that were sent the trade also get it deleted (MDUpdateAction 2) by its MDEntryID, with
  DeleteReason (285) 0;
  a full refresh has no way to withdraw a trade, so full-refresh subscribers see only the
  corrected statistics.

FIX 4.4 Vol. 4 App. D J.1 (trade cancels) restores LeavesQty in its examples, which puts the
quantity back on the book. Real venues do not do that. Xetra mistrades, CME trade busts and
Nasdaq clearly erroneous trades cancel the trade, and the order is not reinstated. LimitForge
follows those venues; J.1 is followed for the message itself.

## Trade corrections

A trade can also stand at another price, as when a venue adjusts an erroneous trade's price
instead of cancelling it (`correct: {trade: 3, price: "100.05"}` step, or
`Venue.correct(tradeId, price)`).

- The quantity, both positions and each order's CumQty, LeavesQty and status stay. Each order's
  AvgPx, and the instrument's VWAP, high, low and last price, count the trade at its new price.
- Allowed in any phase for today's trades that are not busted; a trade may be corrected more
  than once, and busted later (at its corrected price). The price must be positive, on the tick
  and different from the current one. As with a bust, nothing else is rewound: the open and close
  stay the auction prices (so the day's low can be above the open after a correction), and the
  reference price for price ranges and the next day stays the price the trade was made at.
- Events: `TradeCorrected` (public, old and new price) and `FillCorrected` (one per side).
- FIX 4.4: ExecutionReport ExecType=G Trade Correct (Vol. 4 App. D J.2), ExecRefID = the
  corrected fill's ExecID, LastQty and LastPx the trade's quantity and new price, CumQty and
  AvgPx after the correction, Text `TRADE CORRECTED: <qty> @ <old> -> <new> (trade <id>)`. FIX
  4.2: ExecTransType 2 correct with the same ExecRefID, the order's status as ExecType.
- Market data: statistics change. Incremental subscribers that were sent the trade get its entry
  changed (MDUpdateAction 1) by MDEntryID, with the new price.

## FIX 4.4 mapping

| Event | Message | Key fields |
| --- | --- | --- |
| accepted | ExecutionReport | ExecType=0 New |
| fill | ExecutionReport | ExecType=F Trade, LastPx, LastQty, LastLiquidityInd (1 added, 2 removed; omitted for auction fills), SecondaryExecID `T<trade>` shared by both sides of the trade, ExecID `T<trade>-B` or `T<trade>-S` (with `.<n>` appended after the n-th venue reset, since trade ids restart but ExecIDs must not repeat in a session) |
| trade busted | ExecutionReport | ExecType=H Trade Cancel, ExecRefID = the busted fill's ExecID, LastQty and LastPx 0, CumQty / AvgPx without the trade, LeavesQty unchanged, Text `TRADE BUSTED: <qty> @ <price> (trade <id>)` |
| trade corrected | ExecutionReport | ExecType=G Trade Correct, ExecRefID = the corrected fill's ExecID, LastQty and LastPx the new values, CumQty unchanged, AvgPx at the new price, Text `TRADE CORRECTED: <qty> @ <old> -> <new> (trade <id>)` |
| replaced | ExecutionReport | ExecType=5, OrigClOrdID |
| cancelled | ExecutionReport | ExecType=4, Text = reason |
| expired | ExecutionReport | ExecType=C |
| rejected | ExecutionReport | ExecType=8, OrdRejReason (1 unknown symbol, 2 market closed, 3 over a limit: quantity, notional or credit, 4 too late to enter: past an auction cutoff, 6 duplicate ClOrdID, 13 bad quantity, 99 other, such as `PRICE_PROTECTION`), Text = code and explanation |
| cancel/replace rejected | OrderCancelReject | CxlRejResponseTo, CxlRejReason (0 too late: the order is done, or an auction-only order past its cancel cutoff; 1 unknown order, 6 duplicate ClOrdID) |
| good till date (TimeInForce 6, ExpireTime 126 or ExpireDate 432) | ExecutionReport | ExpireTime or ExpireDate echoed. ExpireTime's date picks the trading day by the trading calendar; ExpireDate means the end of that day's session. Both must be trading dates: a weekend or holiday is refused, as is a date before the first trading day. Both may be sent if they name the same day; Expiry is ExecType C; neither can be changed by a replace (restating the same day with ExpireDate alone is not a change) |
| iceberg (MaxFloor 111 on NewOrderSingle) | ExecutionReport | MaxFloor echoed; it cannot be changed by a replace |
| minimum quantity (MinQty 110 on an IOC NewOrderSingle) | ExecutionReport | MinQty echoed; ExecType 4 with Text `MIN_QTY_UNFILLED` if that much could not trade on arrival |
| short sale (Side 5 sell short, 6 sell short exempt) | ExecutionReport | Side 5 or 6 echoed on every report, including a reject; ExecType D with ExecRestatementReason 3 and the new Price when the price test re-prices it, Text `REPRICED <old> -> <new> (…)` |
| post-only (ExecInst 18 = 6 on a limit NewOrderSingle) | ExecutionReport | ExecInst 6 echoed on every report of the accepted order; a replace may leave ExecInst out or restate it, but not change it (OrderCancelReject); ExecType 8 with Text `WOULD_TAKE_LIQUIDITY: …` if it would trade on arrival, an OrderCancelReject for such an amend, ExecType 4 with Text `POST_ONLY_CALL_PHASE` when a call phase starts. Any ExecInst value other than 6, M and N is rejected (OrdRejReason 11) |
| hidden (ExecInst 18 = N on a limit NewOrderSingle) | ExecutionReport | ExecInst N echoed on every report of the accepted order (with 6 for a hidden post-only order); a replace may restate it or leave ExecInst out, not add or drop N. With M it is accepted and the reports say M. MaxFloor (111) on a hidden order is rejected (`INVALID_DISPLAY_QTY`) |
| midpoint peg (OrdType 40 = P, ExecInst 18 = M) | ExecutionReport | OrdType P and ExecInst M echoed on every report of an accepted peg; Price (44) is the optional limit and PeggedPrice (839) where it is pegged now (FIX 4.4; FIX 4.2 has no 839), left out while there is no midpoint. Each re-peg is ExecType D with ExecRestatementReason 3, Text `REPRICED <old> -> <new> (midpoint peg[; limit <limit>])`, or `-> none (…)` when it leaves the book for want of a midpoint. A replace may restate ExecInst M or leave it out, not change it. OrdType P without ExecInst M (primary or market pegs) is rejected, as is ExecInst M on another OrdType, and any PegInstructions field (PegOffsetValue 211, 835–838, 840) |
| extended hours (TimeInForce 59 = 5 GTX, or NoTradingSessions 386 = 1 with TradingSessionID 336 = 6) | ExecutionReport | TradingSessionID 6 (NYSE Pillar's early, core and late) on every report of an eligible order, TimeInForce as stored (a GTX order is a DAY order: 0). 336 = 2 (core) says regular hours only, as does leaving both out; other 336 values (one session alone), more than one, and GTX with 336 = 2 are rejected. A replace may restate eligibility, not change it |
| stop / stop limit (OrdType 3 / 4, StopPx 99) | ExecutionReport | StopPx echoed on every report; a replace may change StopPx (and 44 for stop limit) until triggered |
| stop triggered | ExecutionReport | ExecType=D (restated), ExecRestatementReason=8, Text `TRIGGERED at <price>`; FIX 4.4 has no ExecType for this (5.0 SP1 added L) |
| order status request (H) | ExecutionReport | ExecType=I, OrdStatusReqID echoed, the order's current ClOrdID; OrdStatus=8 if unknown |
| mass status request (AF, FIX 4.4) | ExecutionReport per working order | ExecType=I, MassStatusReqID (584), TotNumReports (911), LastRptRequested (912) Y on the last; OrderID NONE and TotNumReports 0 if there is none |
| mass cancel request (q) | ExecutionReport per order, then OrderMassCancelReport (r) | MassCancelResponse, TotalAffectedOrders; MassCancelRejectReason if refused |

Inbound messages are validated against the standard FIX 4.4 dictionary, and outbound messages
stay within it, because client engines that validate reject anything else (the whole message, not
just the field). So the trade id goes in SecondaryExecID (527), since `TrdMatchID` (880) is not
part of the FIX 4.4 ExecutionReport; and auction fills carry no LastLiquidityInd, since FIX 4.4
defines no auction value for it.

An OrderCancelReplaceRequest may change quantity and price only (and StopPx, for a stop order not
yet triggered). A changed OrdType or
TimeInForce, or a fractional OrderQty, is refused with an OrderCancelReject rather than ignored.

OrderStatusRequest finds the order by OrderID (37) if given, otherwise by any ClOrdID the order
has had, so a client that lost track during a cancel/replace can recover; other participants'
orders are reported as unknown. Status requests change nothing and are not journaled.
OrderMassStatusRequest reports the sender's working orders, in order of entry: MassStatusReqType
7 (all) or 1 (one instrument, Symbol required), optionally on one Side (54). Other types or sides
get a BusinessMessageReject (j) with BusinessRejectReason 0, an unknown symbol 2, a missing
Symbol 5. With no working order the single report has OrderID NONE, OrdStatus 0 and
TotNumReports 0. FIX 4.2 has no such message (QuickFIX/J answers it with a session Reject).
OrderMassCancelRequest supports MassCancelRequestType 1 (one instrument) and 7 (all the sender's
orders), optionally limited to one Side (54, buy or sell); anything else is refused with
MassCancelResponse 0 and MassCancelRejectReason 0, or 1 for an unknown instrument. (Not 99
"other": QuickFIX/J's FIX 4.4 dictionary types the field as a single character, so validating
clients would reject it.)
Mass cancels are journaled as `cancelAll` steps with reason `MASS_CANCEL`.

MassQuote (i) sets quotes as described in [Mass quotes](#mass-quotes): QuoteID (117),
QuoteResponseLevel (301), and quote sets (NoQuoteSets 296, QuoteSetID 302) of entries
(NoQuoteEntries 295: QuoteEntryID 299, Symbol, BidPx 132, BidSize 134, OfferPx 133, OfferSize 135).
It is answered by a MassQuoteAcknowledgement (b) as QuoteResponseLevel asks: 0 (the default) no
acknowledgement, 1 only when an entry was rejected (listing the rejected entries), 2 always
(listing every entry). QuoteStatus (297) is 0 (accepted) unless every entry was rejected, then 5
with QuoteRejectReason (300). Rejected entries carry QuoteEntryRejectReason (368): 1 unknown
symbol, 2 exchange closed, 3 over a limit (or market maker protection tripped), 4 too late, 5 unknown quote, 6 duplicate (a reused
QuoteID), 7 crossed, 9 not authorized (unknown participant, blocked, restricted symbol, currency
not permitted, not enough position to sell); anything else is 8 (invalid
price), as FIX 4.4 has no "other" for entries. Text (58) gives each rejected entry's reason. Quote
fills are ExecutionReports for orders with ClOrdID `<QuoteID>:<QuoteSetID>:<QuoteEntryID>:B` or
`:S` (FIX 4.4 ExecutionReports have no QuoteID; CME likewise puts the QuoteEntryID in ClOrdID).
QuoteEntryIDs need only be unique within their quote set; none of the three ids should contain
`:`, or two different entries could build the same ClOrdID. A QuoteID should be new for every
MassQuote: the venue gives each quote side the client order id built from it, so a reused QuoteID
is a duplicate (and, like any rejected entry, withdraws that instrument's quote on the sides
named). An entry without BidSize or OfferSize takes DefBidSize (293) or DefOfferSize (294); one
without Symbol is rejected as an unknown symbol. The acknowledgement echoes each entry's prices
and sizes as sent. MMProtectionReset (9773, CME's tag) Y lifts tripped
[market maker protection](#market-maker-protection) before the entries are set; quotes the
protection withdraws are ExecutionReports with ExecType 4 and Text `QUOTE_PROTECTION`.
QuoteCancel (Z) with QuoteCancelType (298) 1 withdraws the sender's quotes in the instruments listed
(NoQuoteEntries 295, Symbol), 4 all of them. It is always acknowledged with a
MassQuoteAcknowledgement: QuoteStatus 1 (cancelled for symbol) or 4 (cancelled all) with the
number of quote sides withdrawn in Text, or 5 (rejected) with QuoteRejectReason 1 for an unknown
symbol and 99 for other types. Mass quotes and quote cancels are journaled as `quote` and
`cancelQuotes` steps; FIX 4.2 sessions get a BusinessMessageReject for both.

TradeCaptureReportRequest (AD) reconciles trades: the venue answers from its history (every
trading day since it started or was reset) with one TradeCaptureReportRequestAck (AQ) and then a
TradeCaptureReport (AE) for each fill, bust and correction, in the order they happened (as LSEG's
own trade book download and CME's STP snapshot do). A session sees its own trades; a drop copy
session also those of the participants it covers. The AQ has TradeRequestResult (749) 0,
TradeRequestStatus (750) 0 and TotNumTradeReports (748), or 750=1 with 748=0 when nothing
matches. Each AE echoes TradeRequestID (568) and 748, has LastRptRequested (912) Y on the last
one, a TradeReportID (571) built from the event (the same on every replay), TrdMatchID (880) equal
to the fill's SecondaryExecID (527), LastQty, LastPx, TradeDate, TransactTime, PreviouslyReported
N, and one NoSides entry (Side, OrderID, ClOrdID, the owner in Parties with PartyRole 1). A fill
is TradeReportTransType (487) 0, TradeReportType (856) 0, ExecType F, with its ExecID (17) as on
its ExecutionReport; a bust is 487=1, 856=7 (trade break), 150=H with the busted quantity and
price; a correction is 487=2, 856=5 (no/was), 150=G with the new price. A bust or correction
gives the TradeReportID it replaces in TradeReportRefID (572).
TradeRequestType (569) 0 and 1 are supported and mean the same (every trade here is matched);
others get 750=2 with 749=8. Only snapshots: SubscriptionRequestType (263) other than 0 gets
749=99, ResponseTransportType (725) 1 gets 749=4. Filters, all of which must match: Symbol (an
unknown one gets 749=1), OrderID, ClOrdID, ExecID (a fill's whole history: the fill and its bust
or corrections), TrdMatchID, TradeReportID, Side, ExecType (F, G or H) and NoDates (580: one entry
for "since", two for an inclusive range; TradeDate, with TransactTime if given). Any other filter
gets 749=99 rather than being ignored. Requests are not journaled. FIX 4.2 has none of these
messages.

### FIX 4.2

A session that logs on with BeginString `FIX.4.2` is validated against the FIX 4.2 dictionary and
gets the same messages translated to 4.2 (order status, market data and order entry; there is no
mass cancel or mass quoting in 4.2):

| FIX 4.4 | FIX 4.2 |
| --- | --- |
| ExecType F (trade) | ExecType 1 partial fill or 2 fill, ExecTransType 0 |
| ExecType I (order status) | ExecTransType 3 status, ExecType = the order's OrdStatus |
| ExecType H (trade cancel) | ExecTransType 1 cancel (of the execution in ExecRefID), ExecType = the order's OrdStatus |
| TimeInForce 7 at the close | OrdType 5 market on close or B limit on close (accepted inbound on either version) |
| OrdRejReason / CxlRejReason codes 4.2 lacks | 0 / 2 broker option; the reason is still in Text |
| ExecRestatementReason 8 on a triggered stop | dropped (4.2 defines 0–5); the restatement and its Text stay |
| SecondaryExecID, LastLiquidityInd, OrdStatusReqID, TradingSessionSubID | omitted (not in 4.2) |

Fields are dropped by checking QuickFIX/J's FIX42 dictionary, and a test client validating
against it receives every message type the venue sends.

### Drop copy

`serve --drop-copy RISK` makes `RISK` a drop copy session for every participant;
`--drop-copy DESK=ALGO1,ALGO2` limits it to those participants (repeat the option for several
sessions). A drop copy session gets a copy of each execution report the venue produces for the
participants it covers, whether or not they are connected, in the order the venue produced them.
The copy has the same body and ExecID, OnBehalfOfCompID (115) = the owner, and CopyMsgIndicator
(797)=Y (FIX 4.4 only; 4.2 has no such field). Order status answers, cancel rejects and market data
are not copied. The session is also an ordinary participant: its own orders' reports come to it
once, without 115. Reports the gateway rejects before they reach the venue (a malformed OrderQty,
say) are copied too. Injected faults (`dropNext`, `duplicateNext`) on a drop copy session apply
only to its own orders' reports, never to copies; `ackDelayMs` delays everything it receives.
Quote sides are copied like orders, including the reports the owner does not get because a
MassQuoteAcknowledgement answers for them (a quote placed, replaced or withdrawn on request), so a
drop copy can follow every quote side from start to end.
A drop copy session that missed reports (it connected late, say) can recover the trades of the
participants it covers with a TradeCaptureReportRequest (see the FIX 4.4 mapping above).

### Instrument list

SecurityListRequest (x), FIX 4.4 only, with SecurityListRequestType (559) 4 (every instrument) or
0 (the one in Symbol), as a snapshot and optionally only instruments in Currency (15), answers with
one SecurityList (y): SecurityReqID echoed, SecurityResponseID `SL-<SecurityReqID>`,
SecurityRequestResult (560) 0, TotNoRelatedSym and LastFragment Y, and per
instrument Symbol, Currency (if configured), RoundLot (561, the round lot: the lot size unless
`roundLot` is set) and MinTradeVol (562, the lot size: the smallest order), and Text `tick <size>`, or for a tick table `tick 0.0001 from 0, 0.01 from 1` (each band's
tick and start price): FIX 4.4 has no tick size field. No match gets result 2 (no instruments
found); types 1–3 (security type, product, trading session), type 0 without a Symbol and
subscriptions (263 other than 0) get result 1 (invalid or unsupported request), with no
instruments. A missing or out-of-range 559 is refused with a session Reject by the dictionary.
Instruments are listed whatever the participant's permitted currencies. Instrument currencies
must be three-letter ISO 4217 codes. FIX 4.2 has no SecurityList; its sessions
get a session-level Reject.

### Security status

SecurityStatusRequest (e) with SubscriptionRequestType 0 (now), 1 (now and on every phase change)
or 2 (stop) answers with SecurityStatus (f) on the order-entry session, in the same stream as the
participant's execution reports, so a trading system can stop sending orders when trading stops.
SecurityStatusReqID (324) is echoed, and TransactTime is the venue's virtual time.

| Phase | SecurityTradingStatus (326) | TradingSessionSubID (625) |
| --- | --- | --- |
| opening call, closing call | 21 pre-open (orders collect for an auction) | 2, 4 |
| continuous | 17 ready to trade; 3 resume when it follows a halt or interruption of the day's continuous trading | 3 |
| halted | 2 trading halt; by a market-wide circuit breaker, Text names the level and the end ("Halted by the market-wide circuit breaker (Level 1): orders collect for a re-opening auction at 10:15:00") | 7 |
| volatility interruption | 2 trading halt; Text gives the end of its call phase. When the call ends but is extended until resumed, a new message says so | 9 |
| closed | 18 not available (end of session) | 5 |
| pre-market, post-market session | 17 ready to trade (extended-hours orders); Text says which session | 1, 5 |
| unknown symbol | 20 unknown or invalid | — |

With Limit Up-Limit Down bands in effect, HighPx (332) and LowPx (333) carry the upper and lower
band, and Text adds them and any limit state ("; price band 95.00 - 105.00; limit up"). A
subscriber gets a new message each time the bands change, a limit state starts or ends, or a
trading pause is extended (with its new end in Text).

FIX 4.4 has no pre-close value, so the closing call is 21 as well; 625 tells the two apart. The
FIX 4.2 SecurityStatus has no 21, 625 or Text, so a 4.2 subscriber gets the call phases without a
status, and no interruption end time or explanation.

### Trading session status

TradingSessionStatusRequest (g) with SubscriptionRequestType 0 (now), 1 (now and whenever the
session moves on) or 2 (stop) answers with TradingSessionStatus (h) on the order-entry session.
This is the venue-wide session by the schedule, whatever single instruments do (a halted
instrument does not halt the session; use SecurityStatus for that), except for a market-wide
circuit breaker, which halts the session itself. The venue has one session a
day, TradingSessionID (336) `1`; TradSesReqID (335) is echoed.

| Session | TradSesStatus (340) | TradingSessionSubID (625) |
| --- | --- | --- |
| opening call | 4 pre-open | 2 |
| continuous trading | 2 open | 3 |
| closing call | 5 pre-close | 4 |
| closed | 3 closed | 5 |
| pre-market, post-market session | 2 open (for extended-hours orders); Text says which session | 1, 5 |
| market-wide circuit breaker halt | 1 halted; Text gives the level and the end | 7 |

Each message carries today's TradSesStartTime (341, the venue's start, or the open for a venue
started after it), TradSesOpenTime (342),
TradSesPreCloseTime (343, the closing call) and TradSesCloseTime (344), so an early close day
shows; with extended hours 341 is the pre-market start (whenever the venue started) and TradSesEndTime (345) the post-market
end. TradingSessionID here names the venue's one session (`1`), not the order eligibility values
of execution reports; a new trading day sends a new status. Another TradingSessionID gets TradSesStatus 6
(request rejected) with TradSesStatusRejReason 567 = 1 (unknown or invalid TradingSessionID).
FIX 4.2 has neither, nor 625, so a FIX 4.2 session gets a BusinessMessageReject for an unknown
session and the status without 625. An update is sent as the session moves on, even when every
instrument is halted, and after what the change itself does: "open" follows the opening auction's
fills and "closed" the closing auction's (and the expiry of day orders). A closing auction held up
by a volatility interruption finishes after "closed".

### Market data

MarketDataRequest (V) with SubscriptionRequestType 0 (snapshot) or 1 (snapshot + updates), any
MarketDepth (0 = full book), and MDEntryTypes from 0 bid, 1 offer, 2 trade, 4 opening price,
5 closing price, 7 high, 8 low, 9 VWAP, A imbalance, B volume. A subscription starts with a full
refresh (W). Updates are full refreshes too, or incremental refreshes (X) with MDUpdateType(265)=1:
one per command that changed the instrument, and only if what the subscriber asked for changed.
Incremental entries carry MDUpdateAction (279: 0 new, 1 change, 2 delete) and Symbol; book levels
are identified by side and price (no MDEntryPositionNo), every other entry by its type, and trades
are new entries whose MDEntryID (278) is the trade id (`T<n>`, as in SecondaryExecID). Trade ids
restart after a venue reset, which is why subscribers then get a full refresh first. A level that moves out of the requested depth is deleted, one that moves
in is new. After a venue reset, subscribers get a full refresh again.
Book levels carry NumberOfOrders (346) and MDEntryPositionNo (290); trades appear in the first
snapshot after they happen; the imbalance entry gives the indicative price (270), surplus (271)
and, in Text (58), the paired quantity and surplus side. Every entry carries TradingSessionSubID
(625): 2 opening call, 3 continuous, 4 closing call, 5 closed, 7 halted, 9 volatility interruption. Other entry types, a
negative depth or a duplicate MDReqID are refused with MarketDataRequestReject (Y) and the
matching MDReqRejReason; an AggregatedBook (266) other than Y or N fails the FIX dictionary's
Boolean check, so the session rejects it (Reject 35=3, RefTagID 371=266) before it reaches the
feed. Market data goes through the same per-participant queue as execution
reports, so fault-injected delays apply to it too.

**Order by order.** AggregatedBook (266)=N asks for an order-by-order (market-by-order) book, as
Nasdaq TotalView-ITCH, Cboe PITCH, NYSE Pillar Integrated and CME MDP 3.0 publish: one bid or offer
entry per displayed resting order instead of one per price level (Y, the default, keeps levels).
Hidden orders and midpoint pegs are not shown; an iceberg shows its peak. MarketDepth still counts
price levels, so depth 1 is every order at the best price. Each entry carries the venue order id
as OrderID (37), anonymously (no participant), and MDEntryPositionNo (290) is the order's place in
its price level's queue, 1 being next to trade (the reading the FIX Market Data Optimization working
group recommends; FIX 4.4 has no separate field for it). Snapshots list orders in priority order;
FIX 4.4 snapshots have no MDEntryID, so OrderID identifies them. Incremental refreshes identify
each order by MDEntryID (278) = OrderID:

- A new order is 279=0 with MDEntryPositionNo, the place it takes in its level's queue.
- A new displayed size that keeps the order's place is 279=1 with the new size and no
  MDEntryPositionNo; the orders around it keep their places. Usually it is smaller (a partial fill,
  an amend down), but it can be larger: an auction that trades refills every resting iceberg's
  peak in place, keeping its priority (see Iceberg orders).
- An order that loses its place (a new price, more quantity, an iceberg's fresh peak in
  continuous trading) is deleted
  (279=2) and added again (279=0) under the same id, at the back of its new level, in the same
  message. FIX allows a deleted MDEntryID to be used again; ITCH (Order Replace with a new
  reference number), PITCH (a new Order Id for a refreshed reserve) and Pillar (Replace with a new
  Order ID) instead change the id, which this feed keeps so a client can still follow its own
  order. An iceberg's fresh peak is reported even when its size and place look the same.
- An order that leaves the book (filled, cancelled, expired, moved out of the requested depth) is
  279=2.

Order deletes come first in a message (only a busted trade's delete comes later, after new
trades), then changes and new orders in priority order, so inserting each
new order at its MDEntryPositionNo, in turn, rebuilds every queue exactly. Every order's 625 changes
with the phase, so a phase change is a change (279=1) for every order shown.

Fault injection over `POST /faults {by, …}`:

| Field | Effect |
| --- | --- |
| `ackDelayMs` | delays every message to the participant; changing the delay never reorders messages already queued |
| `rejectNext` | the next orders are rejected with code `INJECTED` (journaled as `failNext`) |
| `dropNext` | the next order-entry responses (any ExecutionReport except a status answer or a pending report, including unsolicited ones such as fills and trade cancels; OrderCancelReject, OrderMassCancelReport) are lost: the venue acts on the request, the client never hears. Status request answers and market data are never dropped, so an OrderStatusRequest is the way back |
| `gapNext` | the next order-entry response goes out with a MsgSeqNum that many higher than expected, as if messages were lost. The client's FIX engine must send a ResendRequest; the venue answers with a SequenceReset-GapFill (123=Y) for the numbers never sent, then the session carries on. An engine that asks for more than the gap also gets the stored report again with PossDupFlag (43)=Y. At most 1,000,000 |
| `duplicateNext` | the next order-entry responses are each sent twice: the copy follows the original with the same body (same ExecID) and PossResend (97)=Y, as after a gateway failover. A client must recognise it by ExecID and not count a fill twice |
| `pendingStates: true` | until set to false, new orders, cancels and replaces that reach the venue are first answered with a pending report, as at venues that acknowledge receipt before acting: Pending New (150=A, 39=A, the OrderID it will have, or `NONE` if rejected) before an order's ack or reject; Pending Cancel (150=6, 39=6) or Pending Replace (150=E, 39=E) before the answer to a cancel or replace of a working order, showing the order as it stands with the request's ClOrdID and OrigClOrdID. Orders the gateway refuses itself (malformed, unsupported) and requests for finished orders get no pending report, nor do mass cancels. Pending reports describe the order fully (type, prices, time in force, peak, expiry). They do not count towards `dropNext`, `duplicateNext` or `gapNext`, which still hit the answer. Drop copy sessions get copies |
| `disconnect: true` | closes the participant's FIX connection without a Logout, as a network failure would; cancel-on-disconnect applies, and the client may log on again |

`dropNext`, `duplicateNext` and `gapNext` count the participant's own order-entry responses, not
drop copies, and are used up when the response is queued: a response still delayed by
`ackDelayMs` when the connection drops is gone with its fault.

## Determinism

The venue is a single-threaded state machine. Its only inputs are commands and clock moves; there
is no randomness and no wall-clock time. In `serve`, FIX and HTTP requests are applied one at a
time on one event-loop thread, in arrival order, and journaled with the virtual time at which they
were applied, so the journal replays to the same events.
[VenueFuzzTest](../src/test/java/limitforge/core/VenueFuzzTest.java) runs 60,000 random
operations (orders, cancels, amends, halts, trade busts and corrections, clock moves) across 40 seeds. After each one it checks
that the continuous book is never crossed, no market order rests outside a call phase, positions
net to the starting holdings, a position-checked participant never goes short, event sequence
numbers have no gaps, every trade not busted has exactly two fills and counts in the volume;
every 25 operations it checks that no order is overfilled and that filled plus open plus busted
quantity equals order quantity, and every 100 that each instrument's VWAP and each order's average
price agree with its standing trades at their current prices. A position-checked participant can only go short through a bust of
its own purchase. It also
checks that equal seeds produce identical event logs.

## Sources

- Deutsche Börse, T7 Release 14.1 Market Model for the Trading Venue Xetra (2026-05-04):
  <https://www.cashmarket.deutsche-boerse.com/resource/blob/4942824/7f80f5406aab402eb2e5e2436ce0821a/data/T7_Release_14.1_-_Market_Model%20_Xetra.pdf>
- Nasdaq TotalView-ITCH 5.0: <https://www.nasdaqtrader.com/content/technicalsupport/specifications/dataproducts/NQTVITCHspecification.pdf>
- Limit Up-Limit Down Plan (restated in full with the 23rd Amendment; Sections V–VII, Appendix A):
  <https://cdn.luldplan.com/plans/LULD-Plan-23rd-Amendment.pdf>; 18th Amendment (no doubling at
  the open): <https://www.govinfo.gov/content/pkg/FR-2019-04-17/pdf/2019-07637.pdf>
- Nasdaq LULD order handling, Rule 4120 (SEC exhibit):
  <https://www.sec.gov/files/rules/sro/nasdaq/2025/34-102661-ex5.pdf>; reopening collars (SEC
  Release 34-79876): <https://www.sec.gov/files/rules/sro/nasdaq/2017/34-79876.pdf>; Nasdaq LULD
  FAQ: <https://m.nasdaqtrader.com/content/MarketRegulation/LULD_FAQ.pdf>
- NYSE Rule 7.11 (SEC exhibit): <https://www.sec.gov/files/rules/sro/nyse/2018/34-82945-ex5.pdf>;
  Cboe LULD FAQ: <https://cdn.cboe.com/resources/membership/LIMIT-UP-LIMIT-DOWN-FAQS.pdf>
- Market-wide circuit breakers: NYSE Rule 7.12 (<https://nyseguide.srorules.com/rules/52dd0a167d46100097a0005056883b3a012>),
  Nasdaq Rule 4121 (<https://listingcenter.nasdaq.com/rulebook/nasdaq/rules/Nasdaq%20Equity%204>), Cboe BZX Rule 11.30
  (<https://cdn.cboe.com/resources/regulation/rule_book/BZX_Exchange_Rulebook.pdf>); Level 3 resumption at 4:00 a.m.
  (SEC Release 34-106380): <https://www.sec.gov/files/rules/sro/nyse/2026/34-106380.pdf>; MWCB Working Group Report:
  <https://www.nyse.com/publicdocs/nyse/markets/nyse/Report_of_the_Market-Wide_Circuit_Breaker_Working_Group.pdf>;
  NYSE MWCB FAQ: <https://www.nyse.com/publicdocs/nyse/NYSE_MWCB_FAQ.pdf>; Cboe MWCB FAQ:
  <https://cdn.cboe.com/resources/techspec/technical-specifications-u-s-market-wide-circuit-breaker-faq.pdf>
- Auction cutoffs: NYSE Rule 7.35B (<https://nyseguide.srorules.com/browse/9f1695867d5110008049005056881d2303>) and
  Rule 7.35A; SEC approval of the removal of NYSE's "legitimate error" window (34-95086):
  <https://sec.gov/files/rules/sro/nyse/2022/34-95086.pdf>; Nasdaq Rule 4702(b) as quoted in SR-NASDAQ-2024-065
  (<https://www.sec.gov/files/rules/sro/nasdaq/2024/34-101620-ex5.pdf>), SR-NASDAQ-2021-004
  (<https://www.sec.gov/rules/sro/nasdaq/2021/34-91096-ex5.pdf>) and 34-89334; Cboe BZX Rule 11.23
  (<https://cdn.cboe.com/resources/regulation/rule_book/BZX_Exchange_Rulebook.pdf>)
- Extended hours: Nasdaq Equity 1 (session definitions) and Equity 4 Rules 4702, 4703, 4752, 4754
  (<https://listingcenter.nasdaq.com/rulebook/nasdaq/rules/nasdaq-equity-4>); Nasdaq INET FIX
  (TimeInForce 5): <https://nasdaqtrader.com/content/technicalsupport/specifications/tradingproducts/inet_fix_sb.pdf>;
  NYSE Pillar Gateway FIX (TradingSessionID 336): <https://www.nyse.com/publicdocs/NYSE_Pillar_Gateway_FIX_Protocol_Specification.pdf>;
  NYSE Arca extended hours (RM-26-08): <https://www.nyse.com/publicdocs/nyse/markets/nyse-arca/rule-interpretations/2026/Extended_Hours_Trading_(Arca_Equities)_(11.10.2026).pdf>;
  Cboe BZX Rules 11.1, 11.6, 11.23 (<https://cdn.cboe.com/resources/regulation/rule_book/BZX_Exchange_Rulebook.pdf>) and
  US Equities FIX (TimeInForce 5 GTX): <https://cdn.cboe.com/resources/techspec/technical-specifications-cboe-titanium-u-s-equities-fix-specification.md>;
  SEC Rule 201 FAQ: <https://www.sec.gov/divisions/marketreg/rule201faq.htm>; LULD Amendment 27:
  <https://www.sec.gov/files/rules/sro/nms/2026/34-106042.pdf>; CTS sale conditions (Form T, odd
  lot I): <https://www.ctaplan.com/publicdocs/ctaplan/CTS_Pillar_Output_Specification.pdf>
- Odd lots and round lots: SEC Release 34-101070 (Rule 600(b)(93)):
  <https://www.sec.gov/files/rules/final/2024/34-101070.pdf>; Nasdaq Rule 4756(c)(2)
  (SR-NASDAQ-2018-096): <https://www.sec.gov/rules/sro/nasdaq/2018/34-84671.pdf>; UTP sale
  conditions: <https://www.utpplan.com/DOC/UtpBinaryOutputSpec.pdf>; LULD Plan (Eligible Reported
  Transactions): <https://www.luldplan.com>; NYSE Rules 7.36, 7.38 and 123C:
  <https://www.nyse.com/publicdocs/nyse/regulation/nyse/NYSE_Rules.pdf>; compliance date order
  34-105656: <https://public-inspection.federalregister.gov/2026-11997.pdf>
- Binance Spot STP FAQ: <https://developers.binance.com/docs/binance-spot-api-docs/faqs/stp_faq>
- Binance order amend keep priority: <https://developers.binance.com/docs/binance-spot-api-docs/faqs/order_amend_keep_priority>
- Coinbase Exchange matching engine: <https://docs.cdp.coinbase.com/exchange/concepts/matching-engine.md>
- FIX 4.4 order state change matrices (OnixS mirror): <https://www.onixs.biz/fix-dictionary/4.4/app_d.html>
- CME iLink trade cancellation (ExecType H, ExecRefID): <https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/457096410/iLink+-+Trade+Cancellation>
- FIX 4.4 market data, MDEntryID and OrderID rules (OnixS mirror): <https://www.onixs.biz/fix-dictionary/4.4/msgType_X_88.html>;
  AggregatedBook: <https://www.onixs.biz/fix-dictionary/4.4/tagNum_266.html>; MDEntryPositionNo:
  <https://www.onixs.biz/fix-dictionary/4.4/tagNum_290.html>; position within a price level (FIX forum, quoting
  the Market Data Optimization working group): <https://forum.fixtrading.org/t/is-mdentrypositionno-the-position-within-a-price-level-or-across-all-price-levels/546>
- Cboe Titanium Multicast PITCH (Modify priority flag, new Order Id on reserve refresh):
  <https://cdn.cboe.com/resources/techspec/technical-specifications-cboe-titanium-u-s-equitiesoptions-multicast-pitch-specification.md>
- NYSE Pillar Integrated Feed (Modify keeps position unless the price changes; Replace with a new Order ID):
  <https://www.nyse.com/publicdocs/nyse/data/NYSE_Pillar_Integrated_Feed_Client_Specification.pdf>
- CME MDP 3.0 market by order: <https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/457575222>
- Eurex T7 Functional Reference 11.1.2 (quotes, sections 5.1–5.6):
  <https://www.eurexchange.com/resource/blob/3470806/362c351541e687c629c5cdd4ce862fec/data/T7_Release_11.1_-_Functional_Reference_v.11.1.2.pdf>
- Cboe U.S. Options BOE (Quote Update, priority on a size reduction, rejected modifications):
  <https://cdn.cboe.com/resources/techspec/technical-specifications-cboe-titanium-u-s-options-boe-specification.md>
- CME Mass Quote Protection (MMProtectionReset 9773):
  <https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/457606136>; Cboe risk limit
  types (rate-based Volume, Count, Percentage of Quote; same-EFID trades not counted):
  <https://cdn.cboe.com/resources/techspec/technical-specifications-cboe-titanium-u-s-options-risk-management-specification.md>;
  Nasdaq SQF "Rapid Fire": <https://www.nasdaqtrader.com/content/technicalsupport/specifications/tradingproducts/sqfnom2.0.pdf>
- CME iLink Mass Quote (QuoteEntryID in ClOrdID; rejected entries cancel the resting quote):
  <https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/715620483/iLink+Mass+Quote>,
  <https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/457703610>
- FIX 4.4 TradeCaptureReportRequest, TradeCaptureReportRequestAck, TradeCaptureReport (OnixS mirror):
  <https://www.onixs.biz/fix-dictionary/4.4/msgType_AD_6568.html>, <https://www.onixs.biz/fix-dictionary/4.4/msgtype_aq_6581.html>,
  <https://www.onixs.biz/fix-dictionary/4.4/msgType_AE_6569.html>; LSEG Millennium Post Trade Gateway
  (own trade book download): <https://www.lseg.com/content/dam/lseg/en_us/documents/londonstockexchange-backup/mit204-post-trade-gateway-fix5.0-issue17.pdf>;
  CME STP FIX snapshot: <https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/599621634>;
  Eurex T7 FIX LF manual (trade reports, no/was and reversals):
  <https://www.cashmarket.deutsche-boerse.com/resource/blob/5409202/963e6606bcb85b642e0265d6baa4907c/data/T7_R.15.0_FIX_LF_Manual_Version_1.pdf>
- FIX 4.4 MassQuote, MassQuoteAcknowledgement, QuoteCancel (OnixS mirror):
  <https://www.onixs.biz/fix-dictionary/4.4/msgType_i_105.html>, <https://www.onixs.biz/fix-dictionary/4.4/msgType_b_98.html>,
  <https://www.onixs.biz/fix-dictionary/4.4/msgType_Z_90.html>; QuoteResponseLevel in the quoting
  scenarios: <https://www.onixs.biz/fix-dictionary/4.3/app_h.html>
