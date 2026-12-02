# Should LimitForge change engine languages?

**Recommendation (December 2026): keep Java as the reference engine. Use
Rust/Wasm when the specific requirement is an editable, offline auction
workbench.** The [working spike](../experiments/auction-wasm/) shows that a
single HTML file can clear a previously unseen bounded limit book without a
backend. It does not run an arbitrary trading session. Keep TypeScript for
the dashboard; do not replace the full matcher on this evidence.

## What the alternatives buy

- **Java:** [exchange-core](https://github.com/exchange-core/exchange-core#quick-start)
  is a Java engine with matching, risk and journaling. Its benchmark does not
  predict ours. Our reason to keep Java is more specific: one implementation
  already runs the auction, continuous phase and sell reservations behind the
  offline and HTTP interfaces. A reader can test those rules today.
- **Rust:** [NautilusTrader](https://github.com/nautechsystems/nautilus_trader#why-nautilustrader)
  uses a Rust core with Python as its control plane. The lesson is to share
  execution semantics across entry points. For LimitForge, a
  [Rust/Wasm module callable from a static page](https://rustwasm.github.io/docs/wasm-bindgen/examples/without-a-bundler.html)
  would add a capability: a visitor's edit could run without a JVM or hosted
  engine. That is a reason to try Rust, not proof that the project will be
  faster. A fair spike should also consider reusing a small Java kernel:
  [TeaVM documents](https://teavm.org/docs/intro/overview.html) both reuse and
  limits around reflection and other JVM APIs.
- **Python:** [PythonMatchingEngine](https://github.com/Surbeivol/PythonMatchingEngine#gateway)
  demonstrates an excellent use case: interactively injecting orders into
  historical replay. If our audience shifts to notebook researchers, expose
  the existing JSON contract in a notebook first. We need not port matching
  rules to make experiments accessible to Python users.

## Evidence specific to this engine

The [original throughput benchmark](BENCHMARKS.md#workload) measures a
one-price continuous batch. Our earlier auction implementation rescanned both sides for
each candidate price. The [cumulative-volume evaluator](../src/main/java/com/trading/engine/AuctionClearing.java)
now builds ordered price levels once and sweeps them. The [auction lab](../examples/auction-lab/)
exposes the resulting curve, checked against an independent rescan in tests.
The [two-revision auction study](../benchmarks/auction/) times real engine
batches and verifies the clearing price and every fill as the price count
changes. Neither experiment compares Java with Rust, measures browser
download time, or establishes order-level tail latency.

Precision is observable, too. In the opening case, bidding
`32.200000000000000000000000000001` returns exactly that fill and opening
price; a [CLI test](../src/test/java/com/trading/api/SimulationCliTest.java)
checks both. Its unscaled integer needs 105 bits. Java's
[BigDecimal](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/math/BigDecimal.html)
supports it; the common Rust [rust_decimal](https://docs.rs/rust_decimal/)
uses a 96-bit coefficient. This is not a limitation of Rust, nor a claim that
venues use such prices. Choose an exact representation or version the input
contract deliberately; do not silently round an accepted request.

This is now visible without reading a test: two opening trades that a browser
`Number` cannot distinguish yield **different closing prices** in the
[midpoint experiment](../examples/auction-lab/#can-the-30th-decimal-place-change-the-close).
Prices cross the browser boundary as decimal strings; only the Java engine
ranks candidates. A browser-native port should pass this pair as well.

## What would change the decision?

1. **The bounded offline task is demonstrated.** A reader can edit the
   closing-reference example in both the Java lab and the Rust workbench.
   Java computes the whole session on a loopback server; the HTML computes
   the auction curve in the browser. See the [actual browser measurement
   and differential checks](../experiments/auction-wasm/#reference-check).
   This is evidence about distribution and correctness for one task, not
   comparative execution speed. A Java-to-browser build of the same kernel
   remains a useful control before taking on two implementations permanently.
2. Before selecting a replacement, match the complete JSON outputs of both
   [rulebook pairs](../examples/rulebook/) plus tests for equal-time ties,
   partial fills, close, rejection order, exact decimals and invalid requests.
   A browser port must preserve price digits at the JavaScript boundary too.
   Passing the first auction alone is not backend parity.
3. Switch the backend only if a deployment constraint or measured user need
   justifies it **and** the candidate can own the contract without two drifting
   engines. Keep the fixtures independent of implementation and preserve
   upstream attribution regardless of language. No full Rust exchange or
   cross-language performance result is implied by this recommendation.
