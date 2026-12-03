# Interactive simulation lab

The dashboard keeps the committed sample session available for replay and adds
a **Simulation Lab** for editable, isolated batches. The lab sends the scenario
to the Java engine and displays its returned executions, rejections, positions,
and auction prices. It does not implement another matching engine in JavaScript.

## Run locally

Start the Java API from the repository root:

```bash
./scripts/run-api.sh
```

In another terminal:

```bash
cd ui
npm ci
npm run dev
```

Open the printed local dashboard URL, select **Simulation Lab**, choose a
synthetic scenario, and run the batch. Edit the JSON to change clients,
instruments, holdings, or orders. Import and export JSON to reproduce a run.
The Java [API contract](API.md) is the authoritative input format.

The development server connects to `http://127.0.0.1:8080` by default. To use
a Java API on another local port, configure its origin when starting the UI:

```bash
SIMULATION_API_URL=http://127.0.0.1:8081 npm run dev
```

The browser calls the same-origin `/api/simulations` bridge. The bridge uses
only its server-side configured target, limits request size to 1 MiB, requires
JSON, checks the request Origin, forwards no browser credentials, and times
out unavailable engines. Responses are bounded to 8 MiB. The Java server retains its loopback default and
does not need cross-origin browser access.

## Understand the results

### Change one order in the recorded session

From **Risk**, choose **Try the bundled B2 case**, or select **Recorded
session: B2** in the lab. Its [editable request](../ui/lib/recorded-session-request.json)
is the API form of the five clients, one instrument and 17 orders in the
repository's three input CSVs. Opening the experiment does not submit it.

1. Run **As recorded: 5 shares**. B2 is rejected for invalid lot size.
2. Select **One lot: 100 shares**, predict whether more shares trade, and run
   again. Only B2's quantity changes; this is a fresh run, not a continuation.
3. Read **Trace sell order B2**. Compare **Executions**, **SIA shares traded**,
   the 10:50 fills, and the final positions. Use **Export result JSON** after
   each run to keep the two reports under distinct filenames.

<details>
<summary>Check the numbers against the Java reports</summary>

No local setup needed to inspect the evidence: open the [recorded session](../ui/public/session.json)
and the [one-lot Java response](../examples/results/recorded-b2-one-lot.json).
The first is the CSV session snapshot; the second is the HTTP simulation
response. Compare their `executions` arrays, not their top-level metadata.

| Java result | As recorded | One-lot edit |
| --- | ---: | ---: |
| Rejections | 3 | 2 (D1 and C2) |
| Executions | 7 | 8 |
| Shares traded | 6,800 | 6,800 |
| 10:50 sell orders filling buy order C3, shares @ SGD | B1: 4,000 @ 32.10; B3: 200 @ 32.20 | B1: 4,000 @ 32.10; **B2: 100 @ 32.10**; B3: 100 @ 32.20 |

In both runs B sells 4,200 shares to C at 10:50. In the edited run, 100
of those shares trade SGD 0.10 lower, reducing total traded value by SGD 10.
All other fills and the final net positions match. Both B2 and B3 belong to
client B, so the counterparties alone cannot tell you which sell order filled.
Look for `"sellOrderId": "B2"` in the edited run's exported executions: the
engine pairs it with buy order C3. In the recorded run B2 appears only in
rejections. The recorded **Overview** is never overwritten by an experiment.

![One-lot Java run: B2 sells 100 SIA to buy order C3; the execution table distinguishes client B's orders B1, B2 and B3.](images/b2-order-lineage.png)

</details>

### Reading other scenarios

![Simulation Lab results for the separate synthetic risk-controls preset: one execution and two rejected orders](images/simulation-lab-results.png)

- Each request creates a fresh engine; earlier runs do not change holdings or
  order IDs in later runs.
- Executions and rejections are different from HTTP validation errors. A
  syntactically valid batch can complete with rejected orders or zero fills.
- Editing a scenario invalidates the in-flight run, preventing an older
  response from being presented as the result of newer input.
- Opening and closing prices are returned only when the corresponding auction
  establishes a price. A missing value is not zero.
- The sample overview's executed-price trajectory uses the exported executions.
  Its depth illustration is labelled separately because the API does not
  export a live order book.

## Hosted runtime

Production builds do not embed the local development target. A hosted Worker
requires a reachable Java service and an explicit `SIMULATION_API_URL` runtime
binding. Without that binding, the lab reports that its backend is not
configured; sample browsing and scenario editing still work.

Sites hosts the web Worker, not the JVM. A visitor's localhost is not the
hosted Worker's localhost. Do not configure a hosted bridge to loopback or
assume that opening the dashboard also starts Java.

The bridge is intended for trusted demonstration environments. Exposing a
shared backend publicly requires an authentication and admission-control
design, as described in [SECURITY.md](../SECURITY.md). The existing Site's
access policy must remain unchanged when publishing an update.

## Verify the full path

```bash
mvn --batch-mode --no-transfer-progress clean verify
npm ci --prefix ui
npm run lint --prefix ui
npm run typecheck --prefix ui
npm test --prefix ui
npm run test:integration --prefix ui
```

The integration check starts the real Java API on an ephemeral loopback port,
calls it through the built dashboard Worker, checks the known example and
request isolation, and stops the Java process. It also verifies empty results,
Java validation errors, cross-origin rejection, and unconfigured-backend
feedback. UI utility and proxy tests run with `npm test`.
