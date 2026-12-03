# LimitForge Dashboard

Choose **Overview** to browse the committed Java session export, or
**Simulation Lab** to change a synthetic order and run a fresh Java batch.
The overview works without a backend. Its fills and positions come from the
fixture; its depth illustration is not a live order book.

To go from a recorded rejection to an experiment, open **Risk** and select
**Try the bundled B2 case**. Run it as recorded, then change only the sell
quantity from 5 to 100 shares. [Walkthrough and expected results](../docs/SIMULATION_LAB.md#change-one-order-in-the-recorded-session).

## Prerequisites

- Node.js `>=22.13.0` for the dashboard
- Java 17+ and Maven for the local simulation API

## Local development

```bash
npm ci
npm run dev
```

Run the commands above from `ui/` and open the printed local URL. To submit
from the lab, start `./scripts/run-api.sh` from the repository root in a
second terminal. A missing Java backend does not prevent sample browsing or
scenario editing. See [Simulation Lab](../docs/SIMULATION_LAB.md) for backend
configuration, request isolation, and hosted limitations.

## Verification

```bash
npm run lint
npm run typecheck
npm test
```

To test the built Worker against the real engine, run `mvn clean verify`
from the repository root, then `npm run test:integration` from `ui/` after
`npm test`. The integration check starts and stops its own Java process.
