# LimitForge Dashboard

An interactive companion UI for the LimitForge matching engine. It presents a
sample trading session through market statistics, an illustrative depth chart,
execution history, rejected orders, and client positions.

## Prerequisites

- Node.js `>=22.13.0`

## Local development

```bash
npm ci
npm run dev
```

Open the printed local URL. Select **Explore the auction lab** for five
verified closing auctions, including two that only differ from the midpoint
by one unit in the 30th decimal place. The static page displays committed engine results;
it has no live backend and makes no requests to the visitor's localhost.
To enter custom prices, start the [Java browser lab](../examples/auction-lab/)
from the repository root instead. Both modes share the same HTML and script.

## Verification

```bash
npm run lint
npm test
```

The production build runs on vinext and is deployable through OpenAI Sites.
