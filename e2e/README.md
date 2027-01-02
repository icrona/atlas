# End-to-end tests

Playwright tests that drive the console in a browser, against the running stack. Chromium only.

| Test | Checks |
|---|---|
| `the console shows the balance of the bank safeguarding account` | The page reads `0.00 SGD` through `edge-api` and `ledger`, with no error in the browser's console ([acceptance test 13](../docs/handover/M1.md#acceptance-tests)) |

## Check it

`make lint-e2e` runs ESLint, the Prettier format check and the type check.

## Run it

From the repository root, with the Node version in [`versions.env`](../versions.env):

```sh
make up
(cd e2e && npm ci && npx playwright install chromium)   # once: downloads the browser
make e2e
```

- The tests open `http://127.0.0.1:8090`. Set `ATLAS_CONSOLE_URL` for another address.
- The HTML report is written to `e2e/playwright-report/`. `npx playwright show-report` in `e2e/` opens it.
- A failed test keeps a trace. The pull-request workflow uploads the report when the job fails.

## Not covered here

- The page's error state. The build has one fixed account, so showing it here needs a second build or a faked request.
  The console's own tests cover it ([`web/src/App.test.tsx`](../web/src/App.test.tsx)).
- API-level journeys through the services. They arrive with the flows that need them.
