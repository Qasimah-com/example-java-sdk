# Demo merchant server (Java)

For the overall flow see [Getting started](../../../../docs/getting-started.md); for installing and
configuring the SDK in your own server see the [Java SDK README](../../README.md).

The backend of the Angular and React demo stores, written with the Qasimha SDK for Java — the part
every merchant writes, and the only place the secret key lives. It implements the same HTTP API as
the Node reference (`sdks/node/examples/demo-merchant-server/`), defined in
[`docs/demo-merchant-backend.md`](../../../../docs/demo-merchant-backend.md), so the web demo stores
run unchanged against it.

Plain Java 11+: the JDK's `com.sun.net.httpserver.HttpServer` and the SDK (whose only dependency is
Jackson). No web framework.

## Build

Needs a JDK 11 or newer. Maven is optional: the Maven Wrapper (`./mvnw`, `mvnw.cmd` on Windows)
downloads it on first use.

```bash
cd sdks/java/examples/demo-merchant-server
./mvnw -q -f ../../pom.xml install -DskipTests   # the SDK into ~/.m2 (until it is on Maven Central)
./mvnw -q package                                # target/demo-merchant-server.jar, one runnable jar
```

With Docker and no local JDK:

```bash
docker run --rm -v "$PWD":/work -v "$HOME/.m2":/root/.m2 -w /work maven:3.9-eclipse-temurin-17 \
  sh -c 'mvn -q -f sdks/java/pom.xml install -DskipTests && mvn -q -f sdks/java/examples/demo-merchant-server/pom.xml package'
```

(run from the repository root). Run the jar on the host, not in that container: in mock mode the
SDK accepts plain `http` only for `localhost`, so the server must reach the mock on
`http://localhost:4301`.

The `/api/qasimha/widget.js` route serves the widget bundle, which is not committed; build it once
from the repository root with `npm --prefix widget ci && npm --prefix widget run build`.

## Run in mock mode

No key, no network: the server talks to the mock Qasimha shipped with the Node example (it needs
only Node.js, no `npm install`).

```bash
# from the repository root
node sdks/node/examples/demo-merchant-server/mock-qasimha.mjs &                # :4301
QASIMHA_WEBHOOK_SECRET=whsec_test_0123456789abcdef \
  java -jar sdks/java/examples/demo-merchant-server/target/demo-merchant-server.jar   # :4300
```

`GET /api/demo/info` answers `{"mode":"mock","backend":"java"}`. The mock's hosted page lets you
approve, decline or cancel; the store's return page then confirms the outcome through this server.

## Run against the sandbox

```bash
QASIMHA_API_KEY=sk_test_… QASIMHA_PUBLISHABLE_KEY=pk_test_… QASIMHA_WEBHOOK_SECRET=whsec_… \
  java -jar sdks/java/examples/demo-merchant-server/target/demo-merchant-server.jar
```

`sk_test_` keys talk to the sandbox; set `QASIMHA_BASE_URL` for another API host.

## Configuration

| Variable | Default | |
|---|---|---|
| `QASIMHA_API_KEY` | — | `sk_test_…`. Unset → mock mode (`sk_test_mockdemo`, `pk_test_mockdemo`). |
| `QASIMHA_PUBLISHABLE_KEY` | — | `pk_test_…`, handed to the browser for the plan quotes. |
| `QASIMHA_BASE_URL` | per key | API host override; also returned to the browser as `apiBaseUrl`. |
| `QASIMHA_WEBHOOK_SECRET` | — | `whsec_…` of your webhook endpoint. |
| `STORE_ORIGIN` | `http://localhost:4200` | Origin of the return URLs (`/checkout/return`, `/cart`). |
| `APP_RETURN_SCHEME` | `qasimhademo` | URL scheme of the mobile demo app, for `"client": "app"` checkouts. |
| `PORT` | `4300` | Listen port, bound to `127.0.0.1`. |
| `MOCK_QASIMHA_URL` | `http://localhost:4301` | The mock Qasimha, in mock mode. |
| `WIDGET_DIST` | `<repo>/widget/dist` | Folder holding `qasimha-widget.js` and `fonts/`. |
| `DEMO_CATALOGUE` | `<repo>/sdks/demo-catalogue.json` | The store catalogue. |

`<repo>` is the first folder, going up from the jar and then from the working directory, that holds
`sdks/demo-catalogue.json`; so the jar runs from the repository root or from this folder. Outside the
repository set `DEMO_CATALOGUE` and `WIDGET_DIST`.

## Endpoints and the SDK calls behind them

| Endpoint | Does | SDK |
|---|---|---|
| `GET /api/qasimha/config` | Publishable key, language, presentation, return URLs, widget URL. Never the secret key. | — |
| `GET /api/demo/info` | `{ mode, backend: "java" }` | — |
| `GET /api/products` | The catalogue, read from `sdks/demo-catalogue.json`. | — |
| `POST /api/checkout` | `{ items, customer, language, client? }`: prices the basket from the catalogue (never from the browser), creates the session in the request language, returns `201 { orderId, orderReferenceId, paymentUrl, merchantUrl }`. `client: "app"` returns to `{APP_RETURN_SCHEME}://qasimha/return` (success, failure) and `…/cancel` instead of the web store; `merchantUrl` echoes the set used. | `checkout().createSession(...)` on the `ar` or `en` client |
| `GET /api/orders/{id}` | The server-side confirmation: `{ status, paid, … }`. The store shows "paid" only from this. | `orders().get(id)` |
| `POST /api/webhooks/qasimha` | Verifies the raw body bytes and logs the event. | `webhooks().constructEvent(rawBody, headers)` |
| `GET /api/qasimha/widget.js`, `/api/qasimha/fonts/{name}.woff2` | The widget bundle and fonts (a CDN in production). | — |

There is one `QasimhaClient` per language: its `language` is the `Accept-Language` the API sees, which
also opens the hosted checkout in Arabic or English. SDK errors answer `422` (API 4xx) or `502` (5xx
or transport) with `{ error, message, fields, requestId }`.

Logs are one JSON line per event — `DEMO_MERCHANT_SERVER_STARTED` (with the masked key),
`CHECKOUT_SESSION_CREATED`, `CHECKOUT_SESSION_FAILED`, `ORDER_CONFIRMATION_READ`,
`WEBHOOK_RECEIVED`, `WEBHOOK_REJECTED` — and never contain a key or customer data.

## Point a demo store at it

The web demo stores proxy `/api` to `http://127.0.0.1:4300` (`web/angular/projects/demo/proxy.conf.mjs`;
`DEMO_BACKEND_URL` points it elsewhere). Start this server (and the mock) on 4300 instead of the Node
one, then run the store as usual — `cd web/angular && npm run demo` — nothing in the store changes.

## Verify

```bash
# from the repository root, mock and server running as above
node tools/demo-backend-contract-test.mjs                 # 29 checks
cd web/angular && npx playwright test                     # the store's ten flows, reusing :4300
```
