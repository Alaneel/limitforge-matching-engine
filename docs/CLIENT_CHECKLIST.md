# What your trading system must handle

A checklist of situations real venues produce and trading systems often get wrong, with what
LimitForge sends and how to make it happen in a test. Commands assume `limitforge serve` on the
default ports, your system logged on as `MY-ALGO`, and the demo instrument `DEMO`. Every one of
these can also be written as steps in a scenario file (see [SCENARIOS.md](SCENARIOS.md)).

`POST /steps` takes scenario steps as JSON, for example:

```bash
curl -X POST localhost:8080/steps -H 'Content-Type: application/json' \
  -d '{"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 60, "price": "100.10"}}'
```

## Orders and fills

| Situation | What the venue sends | What your system must do | How to make it happen |
| --- | --- | --- | --- |
| Partial fill | ExecutionReport 150=F, 39=1, LastQty/LastPx, CumQty, LeavesQty, AvgPx | Book each fill once; take CumQty/LeavesQty from the report | Rest a buy for 100, then `POST /steps` a sell for 60 at its price |
| Several fills from one order | One report per contra order, in price-time order | Apply them in sequence; AvgPx is the venue's | Sweep two or more resting orders at different prices |
| Reject | 150=8, OrdRejReason (103), Text `CODE: explanation` | Mark the order rejected; do not retry blindly | Price off tick, outside the collar, or `POST /faults {"by": "MY-ALGO", "rejectNext": 1}` |
| Malformed order | 150=8, 103=11, OrderID `NONE` | Same as a reject: the order never existed | Send OrderQty 10.5, or MaxFloor 2.5 |
| Self-trade prevention | 150=4, Text `SELF_TRADE` | Expect your own crossing order (or the resting one) to be cancelled | Two participants in one STP group crossing ([example](../examples/self-trade-prevention.yaml)) |
| Good till a later date | ExpireTime (126) or ExpireDate (432) echoed; 150=C on that date | Send the date, not only the time, and a trading date (a weekend or holiday is rejected); expect the order on the next trading day | TimeInForce 6 with ExpireDate tomorrow, then `POST /steps {"nextDay": true}` |
| Iceberg | Only MaxFloor is visible in market data; fills arrive as the peak refreshes | Don't infer total size from the book | Send MaxFloor (111) |
| Order-by-order book | With AggregatedBook (266)=N, one entry per displayed order: OrderID (37) and MDEntryID (278) are the venue order id, MDEntryPositionNo (290) the place in the price level's queue. A fill or amend down is a change, and so is an iceberg peak refilled by an auction (larger, same place); a new price, more quantity or a fresh iceberg peak in continuous trading is a delete and a new entry under the same id, at the back | Don't treat a change as a loss of priority, or assume a change only shrinks, or a delete followed by a new entry with the same id as two orders; insert new entries at 290, not at the end | MarketDataRequest 266=N, 265=1; then an amend up of a resting order |
| Short sales | Side 5 or 6 echoed on every report; under the price test a short sale at or below the bid gets 150=D, 378=3 with the new Price one tick above the bid (and more as the bid falls); an IOC short sale at the bid gets 150=4 `SHORT_SALE_PRICE_TEST`; a market short sale is rejected | Mark every sell correctly; update the order's working price from each restatement; don't treat a restated order as a new one | `restrictShortSales`, then NewOrderSingle 54=5 priced at the bid ([example](../examples/short-sale-price-test.yaml)) |
| Post-only | Limit order with ExecInst (18) 6: ER 150=8 Text `WOULD_TAKE_LIQUIDITY` if it would trade on arrival, `TIF_NOT_ALLOWED_IN_PHASE` in a call phase (`MARKET_CLOSED` after the close); an amend to a crossing price gets an OrderCancelReject and the order is unchanged; resting post-only orders get 150=4 `POST_ONLY_CALL_PHASE` at a halt, volatility interruption or the closing call | Reprice behind the touch rather than resending at the same price; expect your passive quotes to vanish at every auction and re-quote after it | NewOrderSingle 18=6 at the best offer; then a halt with a post-only bid resting |
| Hidden order | ExecInst (18) N echoed on every report; the order is in no market data, yet fills come at its price, ahead of displayed orders at worse prices and behind displayed orders at its own | Don't expect your own hidden order in the book feed; reconcile from execution reports | NewOrderSingle 18=N inside the spread, then an incoming order at the displayed price ([example](../examples/hidden-orders.yaml)) |
| Midpoint peg | OrdType (40) P with ExecInst (18) M: the ack carries PeggedPrice (839) at the midpoint; every move of the quotes (round-lot quotes where a round lot is set) brings 150=D, 378=3 with the new 839 (none while one side has no quote), and fills can be between ticks (LastPx 100.005); 150=4 `PEG_OUTSIDE_CONTINUOUS` at a halt, volatility interruption or the closing call | Track the working price from 839, not Price (44, the limit); accept sub-penny LastPx and AvgPx; expect pegs to vanish at every auction | NewOrderSingle 40=P 18=M between a bid and an offer; then move the bid, and halt |
| Minimum quantity | IOC with MinQty (110): 150=4, Text `MIN_QTY_UNFILLED`, nothing traded unless that much was there; otherwise fills, then 150=4 `IOC_REMAINDER` | Expect no fill at all rather than a small one; don't resend in a loop | NewOrderSingle 59=3, 110=40 against less than 40 in the book |

## Cancel and replace

| Situation | What the venue sends | What your system must do | How to make it happen |
| --- | --- | --- | --- |
| Cancel after the order filled | OrderCancelReject, CxlRejReason 0 (too late) | Keep the fill; the order is done | Cancel an order the venue has just filled |
| Replace below the filled quantity | 150=5, 39=2 (Filled), OrderQty = CumQty | Treat the order as finished | Amend a partly filled order to less than its CumQty |
| Priority after an amend | Quantity down keeps priority; price change or quantity up loses it | Don't assume an amend keeps your place | [amend-and-priority](../examples/amend-and-priority.yaml) |
| Unknown order | OrderCancelReject, CxlRejReason 1 | Reconcile with an OrderStatusRequest | Cancel a ClOrdID that was never sent |
| Pending states | 150=A, 39=A (Pending New) before the ack or reject; 150=6/39=6 (Pending Cancel) or 150=E/39=E (Pending Replace) before the answer to a cancel or replace, showing the order as it stands | Keep the order in its pending state until the answer; after an OrderCancelReject go back to the status it carries; don't treat Pending New as accepted | `POST /faults {"by": "MY-ALGO", "pendingStates": true}` |

## Lost, late and repeated messages

| Situation | What the venue sends | What your system must do | How to make it happen |
| --- | --- | --- | --- |
| Lost ack | Nothing; the venue has the order | Time out, then send an OrderStatusRequest (H) by ClOrdID; the answer is 150=I | `POST /faults {"by": "MY-ALGO", "dropNext": 1}` |
| Late acks | Everything to you is delayed, never reordered | Don't treat a slow ack as a reject; don't resend | `POST /faults {"by": "MY-ALGO", "ackDelayMs": 500}` |
| Sequence gap | A message whose MsgSeqNum skips ahead | Your FIX engine sends a ResendRequest and accepts the SequenceReset-GapFill; nothing is lost; count a PossDup resend once | `POST /faults {"by": "MY-ALGO", "gapNext": 3}` |
| Repeated report | The same report again with PossResend (97)=Y and the same ExecID | Count each ExecID once | `POST /faults {"by": "MY-ALGO", "duplicateNext": 2}` |
| Dropped connection | The connection closes without a Logout. Your working orders are cancelled (cancel-on-disconnect), but no report reaches you, since you were not connected | Reconnect, then reconcile: OrderMassStatusRequest (AF) lists what is still working (nothing, after cancel-on-disconnect); OrderStatusRequest gives 39=4 for each cancelled order | `POST /faults {"by": "MY-ALGO", "disconnect": true}` |
| Too many messages | 150=8 or OrderCancelReject with Text `THROTTLED: …` | Back off; the window is one second of venue time | Configure `maxMessagesPerSecond` for the participant ([example](../examples/message-throttle.yaml)) |

## Reference data

| Situation | What the venue sends | What your system must do | How to make it happen |
| --- | --- | --- | --- |
| Instruments at startup | SecurityList (y): per instrument Symbol, Currency, RoundLot (561) = round lot, MinTradeVol (562) = lot size, Text `tick <size>` (or `tick 0.0001 from 0, 0.01 from 1` for a tick table) | Take lot and tick sizes from the venue rather than hard-coding them; a configuration change then needs no code change | SecurityListRequest (x) with 559=4 ([Python example](../examples/python/limitforge_client.py)) |

## Market phases

| Situation | What the venue sends | What your system must do | How to make it happen |
| --- | --- | --- | --- |
| Session schedule | TradingSessionStatus (h) after TradingSessionStatusRequest (g) 263=1: 340=4 pre-open, 2 open, 5 pre-close, 3 closed, with today's open, closing call and close times (341–344) | Drive start-of-day and end-of-day logic from it rather than a hard-coded clock; on an early close day the times change | `POST /clock` through 09:30, 16:00 and 16:05; an `earlyCloses` day |
| Halt | SecurityStatus 326=2 (subscribe with SecurityStatusRequest); market data 625=7; orders are accepted but nothing trades | Stop expecting fills; decide whether to keep orders in a re-opening auction | `POST /steps {"halt": "DEMO"}`, then `{"resume": "DEMO"}` |
| Volatility interruption | 326=2, 625=9; IOC/FOK orders that would trade outside the range are cancelled with Text `OUTSIDE_PRICE_RANGE` | Expect IOCs to come back unfilled while the market looks liquid | An instrument with price ranges ([example](../examples/volatility-interruption.yaml)) |
| Limit Up-Limit Down | SecurityStatus 332/333 with the bands (Text adds a limit state); an order priced through a band: 150=D, 378=3, Price at the band; a market or IOC remainder beyond it: 150=4, Text `PRICE_BAND`; 15 s at the band: a five-minute pause, 326=2, 625=9, then a reopening auction that may be extended | Keep limit prices inside the bands, track the working price from restatements, expect market orders to stop at the band, and expect pauses (and extensions) in a fast market | An instrument with `luld: 1` ([example](../examples/luld.yaml)) |
| Market-wide circuit breaker | Every instrument at once: SecurityStatus 326=2 with Text naming the level and end; TradingSessionStatus 340=1 (halted); 15 minutes later a re-opening auction and 326=3 in each instrument; Level 3: no more trading that day and no closing auction | Stop all order flow at once, not instrument by instrument; don't resubmit into the halt; at Level 3, expect DAY orders to expire without a closing auction | `POST /steps {"marketWideHalt": 1}`, or a `circuitBreaker` index ([example](../examples/circuit-breaker.yaml)) |
| Extended hours | TradingSessionStatus 340=2 with 625=1 (pre-market) or 5 (post-market) and Text naming the session; SecurityStatus 326=17. Only orders sent with TimeInForce 5 (GTX) or TradingSessionID 336=6 trade, and their reports carry 336=6; other orders are acknowledged (150=0) but wait off the book for the opening auction, or are rejected after the close; extended-hours trades do not move the last price, high or low | Send extended-hours orders only as limit orders, flagged; don't read an acknowledged regular order as working in the pre-market; don't use extended-hours prints as the last sale | Venue `preMarket` / `postMarket` times ([example](../examples/extended-hours.yaml)) |
| Auction cutoffs | A market- or limit-on-close order after the cutoff: 150=8, 103=4 (too late to enter), Text `TOO_LATE: Market-on-close orders are not accepted from 15:55:00, …`; a cancel or replace after the cancel cutoff: OrderCancelReject 102=0 (too late to cancel), the order still working. With a pre-market session the same applies to regular-hours orders waiting for the open (a market order after the market-on-open cutoff, a cancel after the on-open cancel cutoff) | Send on-close orders before the cutoff; after the cancel cutoff treat them as committed, including in risk and position projections; don't retry the cancel | Venue `cutoffs: NYSE` (or `NASDAQ`, `CBOE`) ([example](../examples/auction-cutoffs.yaml)) |
| Odd lots | Orders of any size accepted (e.g. 7 shares of a stock whose round lot is 100); the top of book is the round-lot quote, which can be worse than the best odd-lot price in the depth; a midpoint peg pegs to that quote's midpoint; odd-lot trades change volume but not the last price, high or low | Don't reject or round odd-lot quantities yourself; don't take the depth's best level as the NBBO; expect fills better than the quote; don't move your last price on an odd-lot print (for an auction's trades, compare the auction's volume, not each trade's) | Instrument `roundLot: US` (or a number) ([example](../examples/odd-lots.yaml)) |
| Price protection | A market order that would trade too far from the best price on arrival: fills up to its collar, then an unsolicited 150=4 Text `MARKET_COLLAR` for the rest (a FOK market order: cancelled whole); a limit order priced too far through the best offer or bid: 150=8, 103=99, Text `PRICE_PROTECTION: Buy price … allows up to …`, and an OrderCancelReject for such a replace | Treat a market order as possibly partly filled and cancelled, not as filled or rejected; book the fills before the cancel; don't resend the rest as another market order in a loop; size limit prices from the touch | Venue `priceProtection: NASDAQ` (or `NYSE`, `CBOE`) ([example](../examples/price-protection.yaml)) |
| Pre-trade risk limits and kill switch | An order over the notional or credit limit: 150=8, 103=3, Text `EXCEEDS_MAX_NOTIONAL: …` or `CREDIT_LIMIT: Exposure … would exceed the credit limit of …`; a duplicate one too many: `DUPLICATE_ORDER`; once blocked (credit breached or kill switch), every new order and replace `BLOCKED: …` while cancels still work, and open orders may arrive as unsolicited 150=4 `RISK_LIMIT` or `KILL_SWITCH` | Track exposure yourself and stay under the limit; treat `BLOCKED` as a hard stop that needs a person, not a retry; make sure your cancel path still works when entry is blocked; don't resend identical orders in a loop | Participant `risk: {creditLimit: "1000000", cancelOnBreach: true}`, steps `block` / `unblock` ([example](../examples/risk-controls.yaml)) |
| Auctions | No fills during the call; indicative price and imbalance in market data; one uncrossing | Don't treat a resting crossed order as an error in a call phase | [closing-auction-imbalance](../examples/closing-auction-imbalance.yaml) |
| Auction-only orders left over | 150=4, Text `AUCTION_REMAINDER` | At-the-open / at-the-close orders end after their auction | MOO/MOC orders that don't fill |
| Stop triggered | 150=D, 378=8, Text `TRIGGERED at <price>`, then fills | Show the order as working at the book, not waiting | [stop-orders](../examples/stop-orders.yaml) |
| End of day | DAY orders: 150=C (expired) at the close | Don't carry DAY orders into tomorrow | `POST /clock {"to": "16:05:00"}` |
| Early close | The closing call and auction come hours early on the day before some holidays; DAY orders expire then | Take the close time from the venue's calendar, not a constant; finish closing-auction orders in time | `venue.earlyCloses: {"2027-12-24": "13:00"}` in the venue file |
| Next day | GTC orders and GTD orders for a later date still working; GTD orders due that day expired; TransactTime on the next trading date (Friday → Monday, holidays skipped) | Reload or keep GTC and GTD state; reset daily limits | `POST /steps {"nextDay": true}` ([example](../examples/multi-day.yaml)) |

## After the trade

| Situation | What the venue sends | What your system must do | How to make it happen |
| --- | --- | --- | --- |
| Trade bust | 150=H, ExecRefID (19) = the busted fill's ExecID, CumQty lower, LeavesQty unchanged | Reverse the fill in positions and P&L; don't put the quantity back on the order | `POST /steps {"bust": <trade id>}`; the trade id is SecondaryExecID (527) or the fill's ExecID ([example](../examples/trade-bust.yaml)) |
| Trade correction | 150=G (FIX 4.2: 20=2), ExecRefID (19) = the corrected fill's ExecID, LastPx the new price, AvgPx recomputed, CumQty unchanged | Re-price the fill in P&L and average price; don't book it as a new fill | `POST /steps {"correct": {"trade": 1, "price": "100.05"}}` |
| Reconciliation | Copies of every participant's reports on a drop copy session (797=Y, owner in 115) | Your risk or post-trade system should agree with the order session | `serve --drop-copy RISK` |
| Mass quotes | MassQuoteAcknowledgement (b) only as QuoteResponseLevel (301) asks (0, the default: none); no ExecutionReport for placing, replacing or withdrawing a quote; fills as ExecutionReports with ClOrdID `<QuoteID>:<QuoteSetID>:<QuoteEntryID>:B` or `:S`. A rejected entry (368) also withdraws your quote on the sides it named | Don't assume a rejected update left the old quote in place; send a new QuoteID each time; track a side's open size as what you last quoted minus fills since | MassQuote (i) with 301=2, one entry crossed ([example](../examples/mass-quotes.yaml)); QuoteCancel (Z) 298=4 |
| Market maker protection | After too many quote fills in the window, ExecutionReports 150=4 Text `QUOTE_PROTECTION` for your quotes in that instrument; later MassQuote entries there are rejected with 368=3 until a MassQuote carries 9773=Y | Stop quoting that instrument when the protection trips, rather than resending the same quote; re-arm deliberately with 9773=Y; don't treat it as a session problem: other instruments and plain orders carry on | Participant `quoteProtection` ([example](../examples/market-maker-protection.yaml)); quote, then trade through your quote |
| Trade reconciliation | TradeCaptureReportRequest (AD) 569=1: one AQ (750=0, 748=N, or 750=1 with 748=0) then N TradeCaptureReports (AE), the last with 912=Y; busts (487=1, 150=H) and corrections (487=2, 150=G) refer to the report they replace in 572; unsupported request types, subscriptions or filters are refused in the AQ (750=2) | Reconcile by TradeReportID and TrdMatchID (= the fill's SecondaryExecID 527); apply the history in order, so a busted trade nets to nothing and a corrected one ends at its last price; count reports against 748 rather than waiting for a timeout | Trade, bust and correct a fill (`bust`, `correct` steps), then send AD 569=1; then filter by ExecID, and by a NoDates range |
| Kill switch | 150=4 for each working order, Text `ADMIN` or `MASS_CANCEL` | Show everything as cancelled | `POST /steps {"cancelAll": "MY-ALGO"}`, or send OrderMassCancelRequest (q) |

## Checking the result

Ask the venue what it thinks in the same request as your next step:

```bash
curl -X POST localhost:8080/steps -H 'Content-Type: application/json' \
  -d '{"expect": {"orders": {"MY-ALGO/B1": {"status": "PARTIALLY_FILLED", "cum": 60}}, "positions": {"MY-ALGO": {"DEMO": 60}}}}'
```

A failed expectation answers with the order's whole story. `GET /journal` gives the session as a
scenario file that replays to the same events, so a failure in a live test becomes a regression
test.
