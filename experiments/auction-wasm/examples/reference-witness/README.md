# Which two orders make the reference price matter?

Open the [eight-order receipt](source-receipt.json). The book closes at
101.00 with a reference of 100.00. Lower **only the reference** by one unit
in the 30th decimal place. Which price wins now? Which orders could you
delete and still explain both prices?

<details>
<summary>Check your prediction without installing anything</summary>

Look at the two rows with 20 matched shares: 99.00 and 101.00. Both have zero
imbalance. At exactly 100.00 they are equally near, so the higher price wins
(`HIGHEST_PRICE`). Just below 100.00, 99.00 is nearer
(`NEAREST_REFERENCE`).

Only orders **2 and 7** can trade with each other: a sale of 20 at 99.00
and a bid for 20 at 101.00. Delete the other six and those two outcomes
stay the same. Delete either remaining order and there is no trade. The six
deleted orders *did* contribute candidate rows; they were unnecessary for
this price change, not irrelevant to the whole auction.

For this particular book you can check all 256 subsets: the 64 that keep
orders 2 and 7 all reproduce both price/rule pairs, and the other 192 do not.

Compare the reduced receipts [at the midpoint](reduced-original.json) and
[just below it](reduced-alternate.json). The candidate rows match; compare
`clearingPrice` and `reason`. You can also replay either file in the
[offline workbench](../../) without building the Java tool.

</details>

**Reproduce it.** From the repository root, with Node 22.13+ and the
[built Java JAR](../../#reproduce), run:

```sh
node experiments/auction-wasm/find-reference-witness.mjs \
  experiments/auction-wasm/examples/reference-witness/source-receipt.json \
  99.999999999999999999999999999999 > witness.json
```

Open `witness.json`: `keptPositions` refers to the **one-based** positions
in the original book. Under `receipts`, `original` and `alternate` are
ordinary replayable receipts for the **reduced** book, not the eight-order
source. Copy either receipt object into **Save or replay this auction** in
the [offline workbench](../../). Each includes its own full candidate table.

The tool preserves each observed price **and its reason**, not the full
source table, trade allocations, or the path of prices as orders arrived.
It stops when no *single* order can be removed without losing that result;
it does not promise the smallest possible book for every input. Here, two
orders are provably enough **and necessary**: one limit order cannot trade
with itself to produce two different closing prices.
