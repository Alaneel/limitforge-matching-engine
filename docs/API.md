# Simulation API

The HTTP API runs complete, isolated trading-day simulations. Every request
creates a fresh in-memory engine, so concurrent callers do not share clients,
positions, order books, or order IDs.

This is intentionally a batch API. It preserves the current engine's phase
semantics instead of presenting a misleading single-order endpoint as a live
exchange gateway.

## Start the server

```bash
./scripts/run-api.sh
```

The default address is `http://127.0.0.1:8080`. Pass a different port as the
first argument.

### Docker

```bash
docker compose up --build
```

Compose publishes the API only on the host loopback interface. The container
runs as a non-root user with a read-only filesystem, no Linux capabilities, and
`no-new-privileges` enabled.

## Endpoints

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/health` | Service readiness |
| `GET` | `/api/v1/openapi.json` | OpenAPI 3.1 contract |
| `POST` | `/api/v1/simulations` | Run one isolated simulation |

## Run the example

```bash
curl --fail-with-body \
  --header 'Content-Type: application/json' \
  --data @examples/simulation-request.json \
  http://127.0.0.1:8080/api/v1/simulations
```

The response contains executions, rejections, final non-zero positions, opening
prices, and closing prices. Market orders omit `price`; limit orders require it.
Times determine whether an order enters the opening auction, continuous phase,
or closing auction.

### Run the same JSON without HTTP

Once the JAR is built, pass a request file to the offline command:

```bash
java -jar target/limitforge-engine-1.0.0.jar --simulate examples/simulation-request.json
```

It uses the same bounded JSON reader, validation, engine and response writer
as the POST endpoint. With the default logging configuration, a completed
batch writes just its JSON result to standard output. Rejected **orders**
are part of a successful batch; an invalid **request** instead writes a
diagnostic to standard error and exits nonzero. The offline command does not
listen on a port or create the CSV reports produced by a no-argument run.

The [executable rulebook](../examples/rulebook/README.md) includes complete
requests and expected responses for two one-field experiments.

### Compare two runs

```bash
case_dir=examples/rulebook/opening-boundary
java -jar target/limitforge-engine-1.0.0.jar --compare "$case_dir/before.json" "$case_dir/after.json"
```

Both files are ordinary requests, not saved results. Each gets a fresh engine
and the same 1 MiB input limit. For this pair the report is equivalent to:

```json
{
  "inputChanges": [
    {"path":"/orders/1/time","before":"09:29:59","after":"09:30:00"}
  ],
  "outputChanges": [
    {"path":"/executions/0/price","before":32.20,"after":32.00},
    {"path":"/openPrices/SIA","before":32.20}
  ]
}
```

A missing `after` means the field disappeared, not that its new value is
zero or null. A missing `before` means a field was added. If you edit an
input without affecting the result, `inputChanges` records the edit and
`outputChanges` is empty. Equal numeric values (e.g. `32` vs `32.00`),
object key order and whitespace are not changes.

Paths are JSON Pointers. Equal-length arrays are compared **by position**:
`/executions/0/price` means the first fill in each run, not a shared trade ID.
When an array changes length the report shows both arrays, preserving their
order and any duplicate records. This is a comparison of observable values,
not a causal trace or a patch to apply. For one complete result, use `--simulate`.

A completed comparison exits 0, even when outputs differ. Bad input or usage
exits 2; an internal or output error exits 1. Neither result is printed if
one input fails. There is no comparison HTTP endpoint.

### Explain the engine's auction prices

`--explain-auctions FILE` takes the same bounded request and returns a
single JSON object: `simulation` is the usual response and `auctions` holds
the decisions captured during that run. This is an opt-in offline command;
neither the HTTP response nor `--simulate` adds these candidate lists.
See the [auction lab](../examples/auction-lab/) for a worked closing example,
candidate quantities, tie-break reasons, and the no-price cases.

`--auction-lab [PORT]` is a separate, loopback-only browser launcher.
It serves bundled assets and accepts same-origin JSON requests at
`POST /auction-lab/run` using the same explanation operation. The browser
instead posts to `/auction-lab/run-view`: the response has the same structure
and matching rules, but prices are **decimal strings**, including the price
maps and auction candidates. Share quantities remain JSON numbers and an
absent decision price is still `null`. The browser also sends the form's
prices as decimal strings, so JSON number parsing cannot erase a price digit.
The existing `/run`, CLI and public simulation outputs keep numeric prices. The normal
API server does **not** register the lab. The static dashboard replays
committed results; it does not reach into a visitor's localhost.

## Request boundaries

- `Content-Type` must be `application/json`.
- Unknown or duplicate JSON fields and trailing JSON values are rejected.
- Request bodies are limited to 1 MiB.
- A request may contain at most 100,000 orders.
- Client and instrument identifiers must be unique within a request.
- Domain validation still applies: client, instrument, currency, lot size,
  duplicate order ID, and checked sell-position rules.

Errors use a stable envelope:

```json
{
  "error": {
    "code": "INVALID_REQUEST",
    "message": "At least one client is required"
  }
}
```

## Current boundary

The server binds to loopback only and has no authentication, TLS, persistence,
rate limiting, or recovery journal. It is a local integration and demonstration
surface, not a production exchange gateway.
