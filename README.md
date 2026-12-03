# LimitForge

**A Java exchange simulator with a trading day you can inspect.** Read the orders and the engine’s reports here, replay the session in the dashboard, or submit your own batch to the HTTP API.

Original engine by **EricFan2002**, extended here by **Alan Wang / Alaneel**. [MIT license](LICENSE) · [Attribution and extension history](#attribution)

## Read one order — no installation needed

At 09:29:01, client B offers to sell 5 shares of SIA at SGD 32.10. Later, B sells SIA at that price. **Was order B2 part of that trade?**

1. Find `B2` in the [order input](input_orders.csv). Compare its quantity with SIA’s `LotSize` in the [instrument table](input_instruments.csv).
2. Make your prediction, then find `B2` in the [exchange report](output_exchange_report.csv).

<details>
<summary>Why the matching price is not enough</summary>

SIA trades in lots of 100. B2’s 5 shares fail the lot-size check, so the order never enters the book. The [recorded session](ui/public/session.json) does show B selling 4,000 shares to C at 32.10 at 10:50. That fill names the clients, not their orders. The rejection report is what rules out B2.

</details>

## Change one thing (unmerged experiments)

These previews are not part of the default build. Both examples can be inspected on GitHub:

- **What if B2 sells one lot?** [Compare the three 10:50 fills](https://github.com/Alaneel/limitforge-matching-engine/blob/27b2ea1ec5f31a106b8fd742fe176d0370f3ce39/examples/results/recorded-b2-one-lot.json#L5-L7). The [Simulation Lab draft (#2)](https://github.com/Alaneel/limitforge-matching-engine/pull/2) records the buy and sell order IDs, so you can distinguish B2’s 100 shares from B3’s.
- **Can the 30th decimal place change the closing price?** Two orders stay fixed. Compare the [auction decision at a reference price of 100](https://github.com/Alaneel/limitforge-matching-engine/blob/5f310c7e388cb85ed6d37ca4bb108f6ce118698f/experiments/auction-wasm/examples/reference-witness/reduced-original.json#L19-L35) with the [decision just below 100](https://github.com/Alaneel/limitforge-matching-engine/blob/5f310c7e388cb85ed6d37ca4bb108f6ce118698f/experiments/auction-wasm/examples/reference-witness/reduced-alternate.json#L19-L35). Both price levels match 20 shares; the winner changes from 101 to 99. [Offline Rust/Wasm experiment (#12)](https://github.com/Alaneel/limitforge-matching-engine/pull/12).

## Inside the simulator

[Architecture](docs/ARCHITECTURE.md) · [API contract](docs/API.md) · [Benchmark method](docs/BENCHMARKS.md) · [Java implementation guide](README-JAVA.md)

The engine reads clients, instruments, and orders from CSV, runs opening and closing auctions and continuous matching, and exports executions, rejections, positions, and instrument statistics. The dashboard presents that recorded output, not a live exchange feed.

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

The [benchmark harness](scripts/run-benchmark.sh) measures a deterministic, single-process batch workload. It excludes network transport, persistence, FIX parsing, and concurrent external clients. See [the measured result, environment and reproduction steps](docs/BENCHMARKS.md); batch throughput is not per-order latency or production capacity.

The experimental QuickFIX/J adapter accepts a focused subset of FIX 4.4 New Order Single messages. Immediate acceptance or conversion rejection reports do not represent a complete execution-report lifecycle: engine fills are not routed back through the FIX session. Enable it with:

```bash
java -Dfix.enabled=true -jar target/limitforge-engine-1.0.0.jar
```

Thread-safe collections and synchronization primitives in the implementation do not establish exchange-grade correctness or a production concurrency guarantee. Start with the [architecture and limitations](docs/ARCHITECTURE.md) before extending the matching path.

## Attribution

The original engine is EricFan2002’s work under MIT. Alaneel’s extension history includes dashboard (`c89a6c7`), engine session export (`981aee3`), benchmark (`8d8d38c`), simulation API (`f3ea82b`), and container delivery (`1764aa0`). These identify additions, rather than claiming sole authorship of the engine. See [LICENSE](LICENSE) for the original notice.
