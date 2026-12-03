# Offline auction workbench

This experiment compiles a Rust price selector to WebAssembly and embeds it
with its interface in one HTML file. [Download the demo ZIP](auction-workbench.zip?raw=true)
and extract `index.html`, or build it below. The ZIP is tracked alongside the
source, so its download does not expire with a CI run. Open the HTML directly
from disk. There is no installation for a reader:
no Java service, npm modules, CDN, or hosted backend.

## Same close, different path

Can the closing price tell you which order arrived third? To run it yourself,
[download the workbench (ZIP)](auction-workbench.zip?raw=true), extract it,
and open `index.html`. Under **Starting point**, choose **Sell arrives third**,
then **Buy arrives third**. Note the **Indicative price**, **Can pair** and
**Excess** at step 3 in each run. Compare just those three values at step 4;
then read **Added order**, which records an input rather than a result.

**Prefer to try it here on GitHub?** These are all the inputs. A buy is
eligible at a candidate price if its limit is at least that price; a sell is
eligible if its limit is at most that price. The smaller eligible side sets
how many shares can pair. No shares trade between rows.

| Order entered | Sell arrives third | Buy arrives third |
| --- | --- | --- |
| 1 | Sell 40 at 99.00 | Sell 40 at 99.00 |
| 2 | Buy 100 at 101.00 | Buy 100 at 101.00 |
| 3 | Sell 80 at 100.00 | Buy 60 at 100.00 |
| 4 | Buy 60 at 100.00 | Sell 80 at 100.00 |

At step 3, how many shares can pair at the indicated price? Which side,
if any, has shares left over?

<details>
<summary>Hint for working it out on paper</summary>

Count the eligible buys and sells at **101.00** in each book.

</details>

<details>
<summary>Check your answer: compare the two paths</summary>

| When we'd stop | [Sell arrives third](examples/sell-third-receipt.json) | [Buy arrives third](examples/buy-third-receipt.json) |
| --- | --- | --- |
| After order 3 | 101.00 · 100 can pair · 20 excess **sell** | 101.00 · 40 can pair · 60 excess **buy** |
| After order 4 | 100.00 · 120 can pair · 40 excess **buy** | 100.00 · 120 can pair · 40 excess **buy** |

In the sell-third run, 100 eligible buys face 120 eligible sells at 101.00.
In the buy-third run, the new bid at 100.00 is **not** eligible at 101.00:
100 buys still face only 40 sells. After order 4 the same four orders are
present in both runs, so even the final candidate tables are identical.
The last row's **Added order** is different: a buy in the first run and a
sell in the second. You can identify the sequence from that input record,
but not from the price, paired quantity and excess alone.

</details>

**Try an order that is not a preset.** Return to **Sell arrives third**.
In **Limit orders**, change only line 3 from `SELL 100.00 80` to
`SELL 100.00 60`. Before selecting **Clear auction**, predict: does the
final price stay put? Check the winning row against its closest rival in
the candidate table.

<details>
<summary>Check the one-order edit</summary>

The final price moves from **100.00 to 101.00**. Now both prices can pair
100 shares. At 100.00 there are 160 eligible buys against 100 sells; at
101.00 there are 100 on each side. The smaller imbalance wins
(`MIN_IMBALANCE`). Step 3 is already balanced at 101.00. A dash instead of
“Balanced” at step 1 means no price could trade, not a measured zero excess.

</details>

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

For a precision experiment, choose **Opening auction** and change the bid
to `BUY 32.200000000000000000000000000001 100`. See whether the opening
price retains its last digit, or try the [Java lab’s reference-price experiment](../../examples/auction-lab/).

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

### Which orders explain a change in closing price?

Start with the [eight-order example and its two small replay files](examples/reference-witness/),
or try your own downloaded **closing** receipt. Give the tool a second
reference price, written as an exact decimal:

```sh
node experiments/auction-wasm/find-reference-witness.mjs my-close.json 99.95
```

Java checks the original receipt before reducing it. At each reference,
the smaller book must produce the same winning price **and deciding rule**
as the full book at that reference. The two winners must differ. If they
don't, the command explains what happened instead of printing an example.
The output gives original order positions (starting at 1), plus two ordinary
receipts you can paste separately into the workbench. It uses no network or
Wasm installation, and never edits the input file.

Only whole orders are deleted. The remaining orders keep their original
sequence, quantities and limit prices. Removing any one more order loses
at least one required outcome; the result need not be the shortest possible
subsequence. It first tries orders at the two winning price levels: a
crossing buy/sell pair can sometimes explain a whole book even when deleting
any *single* order from the full book would spoil the result. It then tests
deletions with Java. Intermediate prices, all candidate quantities and the
individual trades are **not** what this tool tries to preserve.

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

## What stays the same when you split an order?

A frozen, already-admitted limit book uses the total quantity on each side at
each price. Reordering the inputs, or splitting an order at the same price
and side without changing those totals, leaves the final candidate table,
winner and deciding rule unchanged when the reference price is fixed. This
is about the final **decision**, not the ordered receipt, intermediate
indications or individual fills. [Try the one-buy / two-buys case](examples/order-split/):
compare the Java reports yourself, without installing anything.

The [bounded equivalence test](equivalence.test.mjs) checks this beyond the
example. Its eight order types are buy or sell, at 99.00 or 101.00, for one
or two shares. It enumerates every ordered nonempty book of one to three
orders: `8 + 8² + 8³ = 584`. It runs each with no reference, the midpoint
100.00, and its two neighbors one unit (10⁻³⁰) away: **2,336 decisions**.

For each reference, those inputs form 128 groups with identical quantities
at each side and price. In 30 groups, even the number of orders varies.
Every member of a group must produce the same complete decision.
Java and Wasm must also match a separate two-price calculation: for example,
at 99.00 both buy levels qualify but only sells at 99.00 qualify. A level
with no submitted orders is not a candidate. Failures include the reference
and the input lines for replay in the workbench.

From the repository root after building the JAR and Wasm:

```sh
node --test experiments/auction-wasm/equivalence.test.mjs experiments/auction-wasm/order-split.test.mjs
```

The 2,336 cases exhaust **this finite domain only**. They do not establish
invariance under order admission, account constraints or changes in execution
priority. The wider, sampled Java/Wasm comparison below is a different test.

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
