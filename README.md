# LimitForge

**A Java exchange simulator for answering “why did this trade happen?”** Change one order field, run the same batch again, and inspect what happened to the fills, rejections and positions.

**Start here, no install:** [Download the offline auction workbench (ZIP)](experiments/auction-wasm/auction-workbench.zip?raw=true), extract it, and open `index.html` in your browser. No terminal, server or account needed.

**Can the closing price tell you which order arrived third?** Under **Starting point**, choose **Sell arrives third**, then **Buy arrives third**. Compare **Indicative price**, **Can pair** and **Excess** at steps 3 and 4. Could you identify the run from just those three values at step 4? Then look at **Added order**: what does it tell you that the result doesn't?

[Compare your explanation or try a one-order edit](experiments/auction-wasm/#same-close-different-path). You can also work through the four orders there without downloading anything. The browser runs a Rust/Wasm price selector; Java is the reference for the full session.

Original engine by **EricFan2002**, extended here by **Alaneel**. [Attribution](#attribution) · [MIT license](LICENSE)

[Architecture](docs/ARCHITECTURE.md) · [API contract](docs/API.md) · [Benchmark method](docs/BENCHMARKS.md) · [Java implementation guide](README-JAVA.md)

## Try a rule before reading the engine

**A seller owns 200 shares. Can an order that never trades prevent another sale?**
Two sell orders ask 33.00 and 32.00. A buyer bids 32.00. In the first run the
expensive ask is for 100 shares; in the second it is for 200. Everything else
is identical. Predict which orders fill, then [see both inputs, results and the explanation](examples/rulebook/README.md#1-can-an-unfilled-order-block-a-trade).

Or try the [opening-boundary case](examples/rulebook/README.md#2-can-two-trades-at-0930-have-different-prices): moving a bid by one second changes the fill price even though the reported execution time is identical.

**Inspect the price calculation itself.** In the [auction lab](examples/auction-lab/),
two closing prices both match 200 shares with zero imbalance. The morning
trade breaks the tie. Run `--explain-auctions FILE` to inspect every price
level considered by the engine and the rule that picked the winner.

**Try it visually:** run the command below from a checkout with Java 17 and
Maven, then open the loopback URL printed by the JAR. Set the opening trade
to 32.30 and rerun: watch the selected closing row move from 31.90 to 32.40.
The engine computes your edit; no account, Node installation or external
service is needed.

```bash
mvn -q package -DskipTests
java -jar target/limitforge-engine-1.0.0.jar --auction-lab
```

The dashboard's **Explore the auction lab** link opens the same interface
in replay mode, with five verified examples and no backend requirement.
Try **Just below the midpoint** and **Just above the midpoint**: two opening
prices that JavaScript's usual number type sees as identical pick different
closing prices. [See the two exact inputs and why the winner changes](examples/auction-lab/#can-the-30th-decimal-place-change-the-close).
For a single HTML file you can share, run `python3 scripts/package-auction-replay.py`
or download the `auction-lab-replay` artifact from a CI run containing this lab.

For an editable offline book, use the workbench linked above. Its **Save or
replay this auction** panel exports the inputs and resulting candidate table
as a JSON receipt; a reviewer can [check it independently against Java](experiments/auction-wasm/#share-and-independently-verify-a-receipt)
without compiling Rust. If changing the reference changes the close,
[find which orders are enough to reproduce both outcomes](experiments/auction-wasm/examples/reference-witness/).

**Can the candidate table tell you how many trades were recorded?** Compare
[one buy for 100 shares with two buys for 60 and 40](experiments/auction-wasm/examples/order-split/).
Both inputs and both complete Java reports are readable on GitHub.

No installation is needed to read the cases on GitHub. To make the engine
show **only what changed**, run this from the repository root (Java 17 + Maven):

```bash
mvn -q package -DskipTests
case_dir=examples/rulebook/opening-boundary
java -jar target/limitforge-engine-1.0.0.jar --compare "$case_dir/before.json" "$case_dir/after.json"
```

The report names one input edit (`/orders/1/time`) and two output changes:
the fill price goes from **32.20 to 32.00**, and the opening price for SIA is
**absent** in the second run. Quantity and execution time don't appear in the
report because neither changed. [How the comparison works](docs/API.md#compare-two-runs).

**Try a third outcome.** Keep the buyer in the opening auction, but raise
its bid from 32.20 to 32.40. Predict the clearing price before running this
from the repository root (macOS/Linux shell). The edit writes a temporary
copy; it does not change the checked-in case.

```bash
lesson_dir=$(mktemp -d)
sed 's/"price": 32\.20,/"price": 32.40,/' examples/rulebook/opening-boundary/before.json > "$lesson_dir/my-open.json"
java -jar target/limitforge-engine-1.0.0.jar --compare examples/rulebook/opening-boundary/before.json "$lesson_dir/my-open.json"
```

<details>
<summary>What should change in the JSON?</summary>

Both `/executions/0/price` and `/openPrices/SIA` should move to 32.40. The time
is still 09:30, the quantity is still 100, and neither order is rejected.
No API server or UI is needed. You can edit the temporary file and rerun the
last command to test another prediction.

</details>

These are synthetic experiments in **LimitForge’s rules**, not predictions of
venue behavior or real trading outcomes. [Why this focus?](docs/DESIGN_REFERENCES.md)

## Explore an exchange session

The engine reads clients, instruments, and orders from CSV, processes opening auction, continuous matching, and closing auction phases, then exports executions, rejected orders, positions, and instrument statistics. The dashboard presents an exported session; its committed JSON fixture is reproducible engine output, not a live exchange feed.

| Entry point | What to inspect |
|---|---|
| [Matching engine](src/main/java/com/trading/engine/OrderMatchingEngine.java) | Order priority and phase processing |
| [Session export](src/main/java/com/trading/report/SessionSnapshotWriter.java) | Engine output consumed by the dashboard |
| [Simulation API](src/main/java/com/trading/api/SimulationServer.java) | Isolated batch requests and JSON responses |
| [Tests](src/test/java/com/trading) | Engine, CSV, export, API, and FIX adapter cases |

## Run locally

Use Java 17+, Maven 3.6+, and the repository root as the working directory. Dashboard development additionally requires Node.js 22.13+.

```bash
mvn clean package
java -jar target/limitforge-engine-1.0.0.jar
```

Input files are `input_clients.csv`, `input_instruments.csv`, and `input_orders.csv`. The run writes exchange, client, and instrument CSV reports plus `output_session.json`.

To refresh the dashboard fixture and start its development server:

```bash
java -Dsession.report=ui/public/session.json -jar target/limitforge-engine-1.0.0.jar
cd ui
npm ci
npm run dev
```

The HTTP simulation API can run separately:

```bash
./scripts/run-api.sh
```

See the [request example](examples/simulation-request.json) and [API guide](docs/API.md), or run the container with `docker compose up --build`.

## Measurement and boundaries

The [benchmark harness](scripts/run-benchmark.sh) measures a deterministic, single-process batch of crossing orders. It excludes network transport, persistence, FIX parsing, and concurrent external clients. See [workload, environment and historical measurements](docs/BENCHMARKS.md) before using a number. Batch throughput is not a comparison with another engine’s command latency.

**What if 4,096 auction orders are spread across 2 prices instead of 2,048?**
The [auction scaling experiment](benchmarks/auction/) times two Java revisions on
the same books and checks that each still produces the expected 1,024 fills.

The experimental QuickFIX/J adapter accepts a focused subset of FIX 4.4 New Order Single messages. Immediate acceptance or conversion rejection reports do not represent a complete execution-report lifecycle: engine fills are not routed back through the FIX session. Enable it with:

```bash
java -Dfix.enabled=true -jar target/limitforge-engine-1.0.0.jar
```

Thread-safe collections and synchronization primitives in the implementation do not establish exchange-grade correctness or a production concurrency guarantee. Start with the [architecture and limitations](docs/ARCHITECTURE.md) before extending the matching path.

## Attribution

The original engine is EricFan2002’s work under MIT. Alaneel’s extension history includes dashboard (`c89a6c7`), engine session export (`981aee3`), benchmark (`8d8d38c`), simulation API (`f3ea82b`), and container delivery (`1764aa0`). These identify additions, rather than claiming sole authorship of the engine. See [LICENSE](LICENSE) for the original notice.
