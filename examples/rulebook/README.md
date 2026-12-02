# The executable rulebook

Each experiment has two complete requests and two expected responses. Both runs
start with fresh state. No account, market data or running service is needed to
read the evidence. Try predicting the result before opening the explanation.

## 1. Can an unfilled order block a trade?

The checked seller owns 200 shares of SIA. First it offers shares at 33.00
(`S1`), then 100 at 32.00 (`S2`). A buyer bids 32.00 for 100. The **only**
edit is the size of `S1`: 100 → 200. The buyer never bids enough for `S1`.

[Before request](sell-reservation/before.json) · [After request](sell-reservation/after.json)

<details>
<summary>Predict which order fills, then reveal the result</summary>

| Engine output | S1 offers 100 | S1 offers 200 |
|---|---|---|
| Executions | 100 at 32.00 | None |
| Rejections | None | S2: position check failed |
| Final SIA positions | BUYER 100, SELLER 100 | SELLER 200 |

An accepted sell reserves inventory for a position-checked client, **before**
it executes. In the first batch, S1 leaves 100 shares available for S2. In
the second, it leaves none. The cheaper order is rejected, and the remaining
ask is above the bid. Zero positions are omitted from the response. Reservations
explain the result; the API does not return a reservation ledger or book depth.

[Before response](sell-reservation/expected-before.json) · [After response](sell-reservation/expected-after.json)

</details>

## 2. Can two trades at 09:30 have different prices?

A seller offers 100 shares at 32.00 before the open. A buyer bids 32.20 for
100. The **only** edit is the bid’s arrival time: 09:29:59 → 09:30:00.
Will the time, quantity or price of the execution change?

[Before request](opening-boundary/before.json) · [After request](opening-boundary/after.json)

<details>
<summary>Predict the price, then reveal the result</summary>

| Engine output | Bid at 09:29:59 | Bid at 09:30:00 |
|---|---|---|
| Execution time and quantity | 09:30, 100 | 09:30, 100 |
| Execution price | 32.20 | 32.00 |
| Opening price for SIA | 32.20 | Absent |

Before 09:30 both orders participate in the auction. At either limit price
the same 100 shares can trade with zero imbalance; without a reference price,
LimitForge breaks this tie at the higher price. At exactly 09:30 the bid
enters continuous trading instead. The opening auction had only a seller,
so it set no price. Its ask carried over and the incoming bid trades at that
resting ask. An execution timestamp alone cannot distinguish the two cases.

[Before response](opening-boundary/expected-before.json) · [After response](opening-boundary/expected-after.json)

</details>

## Verify or change a case

From the repository root, `mvn -Dtest=RulebookTest test` checks that exactly
the declared field changes and that both complete responses match expectations,
including the order of executions. JSON whitespace is not significant.

To inspect just the differences in the reservation case, build the JAR, then run:

```bash
mvn -q package -DskipTests
java -jar target/limitforge-engine-1.0.0.jar --compare examples/rulebook/sell-reservation/before.json examples/rulebook/sell-reservation/after.json
```

Look for the lost fill in `/executions` and the newly rejected S2 in
`/rejections`. The CLI ran both requests; no expected-response files are read.

For a worked variation, follow [“Try a third outcome” in the README](../../README.md#try-a-rule-before-reading-the-engine).
It copies the pre-open case with a higher bid, runs it and gives you two
specific response fields to check. On any OS you can also save a copy of
`opening-boundary/before.json` as `my-open.json`, edit the buy order’s
`price` in a text editor, then pass the original and your copy to `--compare`.
Use `--simulate my-open.json` instead to see your complete result.

The files are also ordinary requests for [the HTTP simulation API](../../docs/API.md).
The expected files are test oracles, not inputs the engine uses to produce an answer.
