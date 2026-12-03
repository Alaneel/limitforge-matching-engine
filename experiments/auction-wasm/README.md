# Can an offline page compute a new auction?

This experiment compiles a Rust price selector to WebAssembly and embeds it
with its interface in one HTML file. [Download the demo ZIP](auction-workbench.zip?raw=true)
and extract `index.html`, or build it below. The ZIP is tracked alongside the
source, so its download does not expire with a CI run. Open the HTML directly
from disk. There is no installation for a reader:
no Java service, npm modules, CDN, or hosted backend.

**Try a price that is not a preset.** In the opening book, leave the 100-share
sell at 32.00. Change the buy to `BUY 32.200000000000000000000000000001 100`.
The result should retain that entire bid as the opening price. Both candidates
can match all 100 shares with zero imbalance; without a reference, the higher
price wins. Drop the bid to 31.99 and neither candidate can trade. Add more
lines to explore other books, or select **Closing reference tie** to repeat the
[Java lab's reference-price experiment](../../examples/auction-lab/).

## Same close, different path

Four orders close at **100.00**, with **120 shares** able to pair and **40**
eligible buy shares left over at that price. Can you tell whether a buy or a
sell arrived third? In the workbench, choose **Sell arrives third**, then
**Buy arrives third**. The first two orders are the same; only the last two
swap places. Compare their third and fourth rows:

| When we'd stop | [Sell arrives third](examples/sell-third-receipt.json) | [Buy arrives third](examples/buy-third-receipt.json) |
| --- | --- | --- |
| After order 3 | 101.00 · 100 can pair · 20 excess **sell** | 101.00 · 40 can pair · 60 excess **buy** |
| After order 4 | 100.00 · 120 can pair · 40 excess **buy** | 100.00 · 120 can pair · 40 excess **buy** |

Even the **entire final candidate table** is identical. The ordered inputs
are not. Each row answers “what if we stopped here?” using all orders entered
so far and the same optional reference. Earlier hypothetical fills do not
consume shares. Excess is measured only at the selected price; without a
winner it is **unavailable**, not a balanced zero.

Try the same question on your own receipt. With the reference JAR built,
these commands recompute every prefix in Java, verify the receipt's full
decision, then print the steps as JSON. No Rust installation is needed:

```sh
node experiments/auction-wasm/verify-receipt.mjs --indications experiments/auction-wasm/examples/sell-third-receipt.json
node experiments/auction-wasm/verify-receipt.mjs --indications experiments/auction-wasm/examples/buy-third-receipt.json
```

These are input positions, not timestamps or exchange messages. There are no
cancellations, intermediate executions or historical market data.
[Why this experiment is framed this way](../../docs/DESIGN_REFERENCES.md#decision-show-what-a-final-price-cannot-reveal).

## Share and independently verify a receipt

After clearing a book, open **Save or replay this auction** and select
**Download verified JSON**. The file carries the ordered inputs, optional
reference, all candidate rows, winner and deciding rule. Prices are decimal
strings so a generic JSON reader cannot round away the 30th place. Editing
an input disables the download until you calculate the new result.

Another reader can open the file in that same panel or paste its JSON. The
workbench recalculates before replacing the displayed book. It points to the
first differing field if the saved decision and recalculation disagree.
Nothing is sent to a server.

The v1 format accepts at most 64 KiB of UTF-8 JSON. Prices must be quoted;
share counts must be written as plain nonnegative integer tokens. Unknown
or duplicate fields are rejected rather than silently ignored.

For an **independent calculation**, use Node 22.13+ and the Java 17 JAR from
this checkout (build it with Maven if needed). No Rust installation, Wasm
binary or UI build is required:

```sh
mvn -q package -Dmaven.test.skip=true
node experiments/auction-wasm/verify-receipt.mjs experiments/auction-wasm/examples/midpoint-receipt.json
# Substitute a receipt downloaded from the workbench:
node experiments/auction-wasm/verify-receipt.mjs limitforge-auction-receipt.json
```

The [sample receipt](examples/midpoint-receipt.json) has two equally
executable prices. Its reference is just above the midpoint, so 32.40 wins.
Change only its saved winner to 31.90: verification should exit unsuccessfully
and name `/decision/clearingPrice`. With a reference, the verifier creates an
opening trade at that price and checks the Java close; without one it checks
the opening auction. For an empty book Java omits the phase, which the
verifier distinguishes from a returned decision. Receipts check reproducibility,
not authorship: an internally consistent receipt is not a digital signature.

## Reproduce

From the repository root, using Node 22.13+ and rustup:

```sh
rustup toolchain install 1.100.0 --profile minimal --target wasm32-unknown-unknown
node experiments/auction-wasm/build.mjs
# Open target/auction-wasm/index.html in your browser.
python3 experiments/auction-wasm/demo_archive.py  # check the distributed file against your build
cargo +1.100.0 test --offline --locked --manifest-path experiments/auction-wasm/Cargo.toml
node --test experiments/auction-wasm/bridge.test.mjs
```

To compare with the actual reference engine, also install JDK 17 and Maven:

```sh
mvn -q package -Dmaven.test.skip=true
node --test experiments/auction-wasm/*.test.mjs
node experiments/auction-wasm/parity.mjs
```

The build prints uncompressed byte counts and SHA-256 digests for the module
and the entire HTML file. It rejects Wasm modules with host imports. All
scripts and module bytes are embedded, and the page's Content Security Policy
sets `connect-src 'none'`. This uses Rust's documented
[`wasm32-unknown-unknown` target](https://doc.rust-lang.org/rustc/platform-support/wasm32-unknown-unknown.html).

## Where the implementations agree — and where they don't

The Rust module accepts a single book: up to 64 already-admitted limit orders,
each with 1–1,000,000 shares. Positive decimal prices below 1,000 can have up
to 30 fractional digits. The bridge converts decimal strings to scaled
integers using `BigInt`; Rust uses `u128`. No binary floating-point price or
JavaScript ranking implementation sits between them. The Java and Wasm
decision reports are compared numerically for prices (trailing zeros do not
change a price); every candidate, its quantities, the reference and the
deciding rule are checked. A completely empty book is checked separately
because the Java report omits empty instruments.

This is **not** a second exchange engine. It has no market orders, order
admission, fill allocation, session timeline, positions or persistence.
In particular, a capacity or precision rejection here is a prototype
boundary, not a Java rule. A matching curve does not prove an entire session
will have the same fills and positions.

## Reference check

On 2026-12-02 the packaged Java 17 CLI and the actual compiled Wasm module
agreed on **142 nonempty books**: 14 directed cases and 128 generated using
the fixed seed `0x51a243d`. The cases cover every decision reason reachable
in a nonempty limit-only book, a 64-level book, one-sided and non-crossing
books, adjacent prices a binary float cannot distinguish, and all three
cases around the Java lab's 32.15 midpoint. Nine invalid inputs were
rejected separately; these are not counted as Java/Wasm matches.

Before receipt support (commit `21a9050`), two local HTTP navigations in the
Codex browser on macOS arm64 each delivered
**55,027 bytes of HTML**, including a **29,884-byte module**. Navigation
Timing reported **55,327 transfer bytes** including overhead. The first default
result was checked and written to the DOM at **47.9 ms** on the initial build
and **31.5 ms** on the final formatted build, from navigation start. Editing the bid to the previously unseen
`32.374000000000000000000000000007` selected that exact price; its bridge +
Wasm call reported **0.1 ms** and **below 0.1 ms**, respectively. The static server logged
no request for the edit. At the upper midpoint neighbor the same 200-share
book selected 32.40 on the nearest-reference rule, as in Java.

These are local observations, not a cold-cache guarantee, paint measurement,
latency percentile, or Java versus Rust speed comparison. To collect your
own readings, expand **What runs here, and what was measured?** on a fresh
navigation and again after an edit. Opening a file from disk has no HTTP
transfer. The automated browser preview was verified over HTTP; its access
policy does not allow direct `file:` navigation.
