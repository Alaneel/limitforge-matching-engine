# What do more auction price levels cost?

Hold the book at **4,096 orders and 1,024 fills**. Spread it across 2, 32, 256
or 2,048 distinct prices. How does the time to process the batch change if the
engine accumulates volume by price instead of rescanning every order at every
price? This is a comparison of **two revisions of LimitForge**, not two languages
or different exchanges.

## Reference result

On 2026-12-02 on one macOS arm64 machine (Corretto 17.0.14, 12 processors
visible to the JVM, fixed 256 MiB heap):

| Distinct prices | Checked close | Rescan `f2b7550` | Sweep `7594162` | Rescan / sweep |
| ---: | ---: | ---: | ---: | ---: |
| 2 | 100.01 | 5.20 ms | 5.39 ms | 0.97× |
| 32 | 100.16 | 5.59 ms | 5.19 ms | 1.08× |
| 256 | 101.28 | 10.21 ms | 5.15 ms | 1.98× |
| 2,048 | 110.24 | 49.05 ms | 5.73 ms | 8.56× |

The sweep **did not win at two prices**. At 2,048 prices it finished the
same batch in about one ninth of the time: the four fork medians ranged
from 48.49–49.32 ms for the rescan and 5.63–5.83 ms for the sweep.
These are timings for this workload and host, not per-order latencies, a
production capacity claim or a performance gate for CI.

How to read the numbers: at each level count, a driver compiled once against
the baseline ran in four independent JVMs per build. Each JVM performed five
warmup batches and seven timed batches. Which build went first alternated by
pair. Each cell is the median of the **four per-JVM medians**, not a pooled
percentile. [Raw report: all 224 timed batches](reference-macos-arm64.json)
includes the fork order, warmup configuration, JAR and driver hashes, and
environment. No samples were removed.

## Reproduce it

From the repository root with both revisions in the local Git history, a JDK
17, Maven and Python 3:

```sh
study=$(mktemp -d)
mkdir "$study/baseline" "$study/candidate"
git archive f2b7550442bff3c7ad366602548b9ea5b1af5d05 | tar -x -C "$study/baseline"
git archive 7594162d47e5531cba957dc3e881ab800dfc6857 | tar -x -C "$study/candidate"
mvn -q -f "$study/baseline/pom.xml" package -Dmaven.test.skip=true
mvn -q -f "$study/candidate/pom.xml" package -Dmaven.test.skip=true
python3 scripts/benchmark-auction.py \
  --baseline-jar "$study/baseline/target/limitforge-engine-1.0.0.jar" \
  --candidate-jar "$study/candidate/target/limitforge-engine-1.0.0.jar" \
  --orders 4096 --levels 2,32,256,2048 --seed 42 \
  --warmup 5 --iterations 7 --forks 4 --output "$study/report.json"
```

Neither revision needs to be checked out over your working tree. The report
records the identities of the two actual JARs; a local rebuild need not have
the same archive timestamp or digest.

## What is held constant?

- One synthetic instrument, two clients, unit-size limit orders, no prior
  trade. Orders arrive at 16:00 for the 16:10 close. Each cent-spaced level
  starting at 100.00 gets the same number of buys and sells. The driver
  shuffles each fresh book with the same seed for both engines.
- Only `OrderMatchingEngine.processOrders` is timed. This includes admission,
  queues, sorting, worker scheduling, matching and position updates. Book and
  engine construction, validation, shutdown, JSON and transport are outside
  the timer. Auction evidence capture is off.
- Every warmup and measured invocation must pass an independent arithmetic
  check. With an even number of levels `P` and `N` divisible by `2P`, the two
  middle prices tie on matched volume and imbalance. With no reference trade,
  the higher one wins: **100.00 plus P/2 cents**, exactly **N/4** unit fills.
  The driver checks the close, each fill's price, size, time, instrument and
  counterparties, the final positions, no opening price and no rejections.

## What changed in the engine?

The earlier price selector walks all N orders to compute volume at **each**
of P prices. At 4,096 orders and 2,048 prices that is **8,388,608 order
visits just for candidate volumes**, in addition to building the set of
prices. The new selector aggregates each order once into a sorted map, then
sweeps 2,048 levels with running buy/sell totals. Map operations cost up to
O(log(P+1)); an order visit and a map update are not equal-cost operations.
The selector moved from a repeated O(NP) scan to O(N log(P+1) + P); the
whole batch still does other work. For example, the newer engine also skips
empty auction workers, so the wall-clock difference is not a measurement of
that loop alone.
