# Web console

A React and TypeScript single-page app, built with Vite ([ADR-0018](../docs/adr/0018-console-as-a-react-single-page-app.md)).

Today it is one page: a header, and the balance of one ledger account. By default that is the bank safeguarding
account. It has no login, no router and no other screen.

## Run it

`make up` from the repository root builds the image and serves the page at <http://127.0.0.1:8090>.

For development with reload, run the services with `make up-core` and then:

```sh
cd web
npm ci
npm run dev
```

- The dev server forwards `/dev/v1/` to `http://127.0.0.1:8080`. Set `ATLAS_EDGE_API_URL` for another address.
- The dev server does not send the security headers below. Only the container does.
- You need the Node version in [`versions.env`](../versions.env). [`.nvmrc`](.nvmrc) repeats it.

## Commands

Run these from the repository root.

| Command | Does |
|---|---|
| `make generate-web` | Writes `src/api/gen/` from the OpenAPI file |
| `make test-web` | Generation, then the tests (Vitest and Testing Library) |
| `make lint-web` | Generation, ESLint, the Prettier format check and the type check |

`npm run build` in `web/` writes `dist/`. `npm run format` rewrites the files.

## How the page reaches the API

The browser asks its own origin for `/dev/v1/...`. The web server of the container forwards that to `edge-api` inside
the Compose network. So there is no CORS.

```mermaid
flowchart LR
    BROWSER["Browser"] -->|"page and /dev/v1/"| CONSOLE["console<br/>nginx"]
    CONSOLE -->|"/dev/v1/"| EDGE["edge-api"]
```

The route exists only in the `local` and `ci` profiles of `edge-api`.

## The API client

- [openapi-ts](https://heyapi.dev) generates types from [the contract](../contracts/openapi/edge-api.yaml). The one
  request is written by hand in [`src/api/client.ts`](src/api/client.ts).
- The generated code is not committed. Every script that needs it generates it first.
- `package.json` overrides three of the generator's packages with releases that fix published advisories. Remove an
  override once the generator no longer needs it.
- Not chosen: `openapi-typescript`. npm marks it as in maintenance mode, with no further security fixes.
- TypeScript stays on 6.0 until `typescript-eslint` supports 7.

## Money

The contract sends an amount as a JSON number, which is exact only up to 2^53 - 1 minor units. A larger amount is shown
as an error, not as a rounded number. The formatting uses integer arithmetic ([`src/money.ts`](src/money.ts)).

## Configuration

Fixed when the page is built.

| Name | Default | Meaning |
|---|---|---|
| `VITE_ATLAS_ACCOUNT_ID` | The bank safeguarding account | The account the page shows |

With Compose, set `ATLAS_CONSOLE_ACCOUNT_ID` before `make up`.

## Security headers

[`nginx.conf`](nginx.conf) sends these on every answer:

- `Content-Security-Policy`: scripts, styles, images and connections from the console's own origin only, no inline
  script, and `frame-ancestors 'none'`.
- `X-Content-Type-Options: nosniff`
- `Referrer-Policy: no-referrer`
- `X-Frame-Options: DENY`

The other [browser rules](../docs/adr/0018-console-as-a-react-single-page-app.md#browser-rules) are about tokens,
sign-in and the API hosts. They arrive with login in milestone 3, which also adds the identity provider to
`connect-src` and tests each rule.
