# Can a price table tell you how many trades were recorded?

A seller offers 100 shares at 32.00. In the [first request](baseline.json),
one buyer bids for all 100. In the [second](split.json), the same buyer bids
for 60 and 40 in separate orders. All three orders in the second run have
the same limit and timestamp. Predict which fields change: the clearing
price, the candidate row, the execution list, or the final positions?

**Check on GitHub:** open the [baseline Java report](baseline-report.json)
and the [split Java report](split-report.json). Compare `auctions[0].decision`
first, then `simulation.executions`. Both files are checked against fresh
Java output in CI.

<details>
<summary>Explain the difference</summary>

The only change is splitting BUYER's 100-share bid into 60 and 40 shares,
with a distinct second order ID. At 32.00 both runs have 100 eligible buys
and 100 eligible sells. The complete price decision is identical, including
zero imbalance and reason `ONLY_CANDIDATE`.

Java records one 100-share execution in the first run and two executions
(60, 40) in the second. Both leave BUYER at +100 and SELLER at −100.
The matching code breaks a time tie by order ID, but executions themselves
carry no order IDs: the output does not directly identify which order filled.

</details>

**Try it offline:** enter `BUY 32.00 100` then `SELL 32.00 100` on separate
lines in the [workbench](../../), with the reference empty. Then replace the
first line with `BUY 32.00 60` and `BUY 32.00 40` on two lines. Clear the auction after each
edit. The workbench can reproduce the price decision; it does not allocate
fills. For those, run the original requests with the Java JAR:

```sh
java -jar target/limitforge-engine-1.0.0.jar --explain-auctions experiments/auction-wasm/examples/order-split/baseline.json
java -jar target/limitforge-engine-1.0.0.jar --explain-auctions experiments/auction-wasm/examples/order-split/split.json
```

With Node 22+, the built Java JAR and the built Wasm kernel:

```sh
node --test experiments/auction-wasm/order-split.test.mjs
```

The test runs these checked-in requests directly in Java, verifies the limited
input change and execution difference, and independently reproduces both
complete price-discovery decisions with Wasm. `AUCTION_JAR` and `AUCTION_WASM`
can select existing local builds.
