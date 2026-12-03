# Design references

LimitForge focuses on executable explanations of its batch matching rules.
These official projects informed how examples should be presented and checked;
their broader capabilities also help define this project's scope.

For the implementation choice, see [Should LimitForge change engine languages?](ENGINE_LANGUAGE.md).

| Reference | Relationship and useful practice | When to choose it |
| --- | --- | --- |
| [exchange-core](https://github.com/exchange-core/exchange-core#quick-start) | A direct Java engine peer. Its quick start links a runnable integration example and identifies an observable expected result; its scope includes matching, risk/accounting, and journaling/snapshots. | Embedding a stateful exchange core through a Java API, with application interfaces supplied separately. |
| [Surbeivol/PythonMatchingEngine](https://github.com/Surbeivol/PythonMatchingEngine#orderbook) | A direct price-time order-book peer, with an adjacent [historical-replay Gateway](https://github.com/Surbeivol/PythonMatchingEngine#gateway). Its examples show submitted orders, resulting trades, and the resulting book. | Historical Level 3 replay and order experiments involving simulated market-access latency. |
| [ABIDES RMSC03](https://github.com/abides-sim/abides/wiki/RMSC03) | An adjacent agent-based market simulator. Its tutorial runs a seeded baseline, adds an execution agent, and compares outcomes across participation levels and seeds; a [demo script](https://github.com/abides-sim/abides/blob/master/scripts/rmsc03_demo.sh) makes the experiment repeatable. | Research involving interacting agents and their responses to an intervention in a synthetic market. |
| [NautilusTrader reports](https://nautilustrader.io/docs/latest/concepts/reports/#fills-report) | An adjacent trading framework. Its fills report keeps individual fills distinct from order summaries and positions, and exposes trade identifiers. | Post-run analysis that needs individual fill identity, order metadata, or portfolio reporting. |

## Decision: two small, executable case pairs

The rulebook uses synthetic inputs and changes exactly one field per pair:

| Case | Input change | Checked outcome |
| --- | --- | --- |
| [Sell reservations](../examples/rulebook/sell-reservation/) | `/orders/0/quantity`: `100` → `200` | The first sell reserves all available seller inventory in the changed case. The second sell is rejected, and executions change from one to zero. |
| [Opening boundary](../examples/rulebook/opening-boundary/) | `/orders/1/time`: `09:29:59` → `09:30:00` | With a sell at `32.00` and a buy at `32.20`, both cases execute once at `09:30`. The execution price changes from `32.20` to `32.00`; `openPrices` changes from `{"SIA":32.20}` to an empty object. |

Each directory contains `before.json`, `after.json`, `expected-before.json`,
and `expected-after.json`. The expected responses make executions, rejection
reasons, final positions, and auction-price maps reviewable. Automated checks
run the actual Java simulation and compare its complete output with those
expectations, while also verifying that only the declared input field changed.

**What we borrowed:** ABIDES makes the baseline explicit; NautilusTrader makes
the unit of observation explicit. LimitForge's [offline comparison](API.md#compare-two-runs)
takes two independently executed requests and reports changed request fields
separately from changed result fields. An unchanged fill count can hide a
different price. Conversely, a real input edit need not change any output.
Our execution records have no trade IDs: comparing prices at array index zero
does not establish that the trades are the same event across both runs.

This makes the onboarding question concrete: change one field, run both cases,
and explain the observed difference. These examples describe this
implementation's behavior for the supplied inputs. They do not model reactive
agents, historical order flow, network latency, or real-market impact, and
they do not establish compatibility with the referenced engines.

The audience hypothesis is narrower than “traders”: a developer learning or
reviewing exchange rules wants to reproduce a surprising trade without first
integrating an exchange stack. A useful next check is to ask a new reader to
predict the opening-boundary outcome, find the two response fields that
distinguish it, and try a new timestamp without author help. A passing test
suite establishes the mechanics, not that readers find the explanation useful.

## Decision: show what a final price cannot reveal

The [PythonMatchingEngine Gateway](https://github.com/Surbeivol/PythonMatchingEngine#gateway)
lets a user advance historical orders and inspect the book. A useful idea for
us is letting a reader stop partway through an experiment. Latency and
historical replay, which matter to that project, are not needed to answer our
question. [Coinbase's auction-mode guide](https://help.coinbase.com/en/exchange/trading-and-funding/what-is-auction-mode-)
distinguishes indicative prices during collection from matching at the end.
[Nasdaq's NOII field definitions](https://www.nasdaqtrader.com/content/technicalsupport/specifications/dataproducts/TVAggSpecification.pdf#page=14)
report paired shares, unpaired shares and their side at a specified price.

Our [two arrival orders](../experiments/auction-wasm/#same-close-different-path)
let someone reproduce a narrower claim with two implementations: two books can
have identical **final decisions**, even though the side with unpaired shares
earlier in the collection was opposite. The UI computes hypothetical closes
with Rust/Wasm; Java can independently reconstruct every step from a saved
receipt. This is an explanation of **LimitForge's** selection rule, not a
Nasdaq feed implementation or a claim about what either venue would execute.

### Let readers try a fresh input before showing the answer

The [DuckDB-Wasm overview](https://duckdb.org/docs/2.0/clients/wasm/overview#try-it-yourself)
puts a working browser shell before installation instructions.
[SQLBolt's first exercise](https://sqlbolt.com/lesson/select_queries_introduction)
asks readers to change a working query. For the auction workbench, the equivalent
is opening one file, comparing two orders of arrival, then changing a sell
from 80 shares to 60 and explaining which candidate wins. There is no need to
learn the Java API before doing any of these.

On the [earlier branch README](https://github.com/Alaneel/limitforge-matching-engine/blob/d514adfe24572c11c6a13a38834280ef302ff657/README.md),
the visual lab's Maven command came before the offline option, and the
arrival-order link disclosed the answer. The [new entry](../README.md)
links directly to the ZIP; the exercise keeps its numerical answers under
disclosures and gives a no-download reader all four orders.

A fresh agent using the extracted page caught an ambiguity: “the last row”
includes **Added order**, which *does* distinguish the two paths. The exercise
now asks about the price, paired quantity and excess first, and the recorded
input separately. This is the distinction between explaining an auction
result and reconstructing it from its input history.

**How to check this with a new reader:** give them the branch README, not
the ZIP or an answer key. Ask what they can infer from the last row, then
ask them to predict the result of the one-order edit before running it.
Note where they first need help and whether they can explain the result
using the candidate quantities. A working download and agreement between
Java and Wasm establish that the exercise is reproducible. Neither those
checks nor an agent walkthrough establish how real visitors use it.

## Decision: test equivalent inputs and show a boundary

[Liquibook](https://github.com/enewhuis/liquibook) distinguishes price-level
depth (including both order counts and total quantities) from individual fill
and trade notifications. LimitForge's **candidate table** is narrower: it
records eligible quantities, not the number of orders. The
[one-buy / two-buys example](../experiments/auction-wasm/examples/order-split/)
makes the consequence observable, without implying that Liquibook uses the
same auction rules.

[SQLite's sqllogictest](https://www.sqlite.org/sqllogictest/doc/trunk/about.wiki)
compares engines and can give logically equivalent queries the same result
label. We borrowed the distinction: checking two engines on the *same* input
is useful, but it does not check what should stay unchanged across *different*
inputs. Our [two-price experiment](../experiments/auction-wasm/#what-stays-the-same-when-you-split-an-order)
groups inputs by side and price totals, checks a separate arithmetic answer,
and pairs the invariance claim with real Java executions that do change.

## Decision: reduce an explanation to orders someone can replay

[exchange-core's quick start](https://github.com/exchange-core/exchange-core#quick-start)
gives a runnable order example and a concrete expected result. For LimitForge
we also want the reverse journey: starting from a visitor's surprising result,
which orders are enough to reproduce it? [C-Reduce](https://github.com/csmith-project/creduce)
uses a test to specify the property that must survive shrinking. The important
design choice here is that property, not the text size of the saved JSON.

In the [reference-price example](../experiments/auction-wasm/examples/reference-witness/),
Java must reproduce the source receipt, then deliver the original pair of
**prices and rule labels** on the retained orders at the same two references.
Testing merely for “any price difference” could keep a different explanation.
The output is two existing-format receipts, so the browser can replay the
result without knowing anything about how the orders were chosen.
