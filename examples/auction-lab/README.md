# Why did the close clear at the lower price?

The session opens with one trade at 32.00. At the close, a seller offers 200
shares at 31.90 and a buyer bids 32.40 for all 200. Both prices can fill the
entire order. **Which price wins?**

```bash
mvn -q package -DskipTests
java -jar target/limitforge-engine-1.0.0.jar --explain-auctions examples/auction-lab/reference-at-close.json
```

<details>
<summary>Reveal the closing decision</summary>

| Candidate | Eligible to buy | Eligible to sell | Can match | Unpaired | Distance to 32.00 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 31.90 | 200 | 200 | 200 | 0 | **0.10** |
| 32.40 | 200 | 200 | 200 | 0 | 0.40 |

The two prices tie on quantity and imbalance. The last trade was at 32.00,
so **31.90** wins on distance to the reference price. Look for
`auctions[1].decision.reason == "NEAREST_REFERENCE"` and
`simulation.closePrices.SIA == 31.90`. These come from the **same run**.

Now change **both opening prices** to 32.30 in a copy of the request. Leave
the closing orders unchanged. The closing curves still have the same four
quantity columns, but the closer price is now **32.40**.

</details>

## Can the 30th decimal place change the close?

The midpoint between 31.90 and 32.40 is **32.15**. Keep both closing orders
fixed and change only the price of the opening trade:

| Opening trade (SGD) | Where is it? | Closing price | Rule separating the two candidates |
| --- | --- | ---: | --- |
| `32.149999999999999999999999999999` | Midpoint minus 10⁻³⁰ | 31.90 | Nearest reference |
| `32.15` | Exact midpoint | 32.40 | Higher price |
| `32.150000000000000000000000000001` | Midpoint plus 10⁻³⁰ | 32.40 | Nearest reference |

Try the **Just below** and **Just above** presets in either version of the lab.
In the local version, type the exact midpoint to see the tie-break change.
All three opening prices round to the same JavaScript `Number`. Here the web
form sends decimal strings and the receipt returns them as strings: you can
inspect the original digits used by Java, with no price comparison delegated
to the browser. This is a synthetic precision test, not a venue tick-size rule.

## Reading any decision

**Use the browser lab:** launch `java -jar target/limitforge-engine-1.0.0.jar --auction-lab`
and open the address it prints. The JAR hosts both the page and the real Java
engine on loopback; Ctrl-C stops it. Optional example: `--auction-lab 8081`
requests a specific port. The browser exercise accepts prices from 0.01 to
999.99 inclusive with at most 30 decimal places. That's a UI limit for this synthetic
stock, not the engine's decimal limit. Use the JSON CLI to edit other fields.

The dashboard links to a static version: switch between the original close,
a higher reference price, a non-crossing bid, and the two midpoint neighbors.
These are **stored Java
reports**, not live calculations. From the repo root, run
`python3 scripts/auction-lab-fixtures.py --check` against a freshly built JAR
to verify all five reports. To update them after an intentional rule change,
run the script without `--check`.

For a portable copy, run `python3 scripts/package-auction-replay.py` from
the repository root. Open `target/auction-lab-replay.html` directly or send
that one file to a reader. Its script, style and five Java results are
embedded; browsing them makes no network requests and does not need Java.

Each row corresponds to a distinct submitted limit price. Eligible buys are
market buys plus limits at or above that price; eligible sells are market sells
plus limits at or below it. Quantities are **remaining shares**, not order counts.
Matched quantity is the smaller total; imbalance is the absolute difference.
The engine reports books after admission and sell reservation, before auction fills.

1. Maximize matched quantity (`MAX_VOLUME`).
2. Minimize imbalance (`MIN_IMBALANCE`).
3. If a positive reference price exists, prefer the closest candidate
   (`NEAREST_REFERENCE`).
4. If still tied, choose the higher candidate (`HIGHEST_PRICE`).

`reason` names the rule that finally separates the winner from the best
alternative. `ONLY_CANDIDATE` means one limit price with a positive match.
`NO_CROSS` means no volume can execute at any candidate; `NO_LIMIT_PRICE`
means there is no candidate, e.g. only market orders. Neither case sets a
clearing price. Books empty on both sides are omitted; a one-sided book is
included. Results are ordered by phase (open, then close) and instrument.

This is an after-the-fact explanation of **LimitForge's** auction. Nasdaq's
[Opening and Closing Cross FAQ](https://www.nasdaqtrader.com/content/productsservices/trading/crosses/openclose_faqs.pdf)
illustrates why paired shares and imbalance are useful to publish. LimitForge
does not implement Nasdaq's full rules or disseminate an indicative live feed.
