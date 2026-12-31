# ADR-0018: Console as a React single-page app

- Status: Proposed
- Date: 2026-12-31

## Context

Marketplace staff and operators need screens. [The scope](../01-scope.md) lists them. The console is internal, and
memory on a laptop is limited.

## Decision

- Build a single-page app with React and TypeScript, built with Vite.
- Generate the API client from the OpenAPI document.
- Use a query library for server state.
- Serve it as static files.
- It talks only to `edge-api`.
- The marketplace console and the operator console each have their own host and their own client at the identity
  provider. Each client allows only its own host as redirect address and web origin.
- The simulator panel, in development only, uses `/dev/v1/simulator/...` on `edge-api`, which forwards to `bank-sim`.
  The route exists only in the local and CI profiles and needs the `ops_admin` role.
- It signs in through Keycloak (the identity provider) with OpenID Connect, using the authorisation-code flow with PKCE
  (a safeguard for apps that cannot keep a secret). Milestone 3a confirms that Keycloak supports this for the console.
- Every sign-in needs a second factor ([ADR-0022](0022-console-sign-in-with-a-second-factor.md)).
- Access tokens live 5 minutes. The console keeps them in memory only, never in browser storage.
- Step-up (a fresh sign-in before a sensitive action): when `edge-api` answers `STEP_UP_REQUIRED`, the console sends
  the user to sign in again, then repeats the request with the same `Idempotency-Key`.
  - The sign-in reloads the page. The console keeps the pending command (its route, body and key, never a token) in
    the browser's session storage, for that tab, for at most 5 minutes.
  - It is stored with the user's subject (the identity provider's id for the user). It is dropped if another subject
    returns, and at sign-out.
  - Only sensitive routes can be stored.
  - After the user returns, the console shows the whole route and body and asks for confirmation before sending.
- The roles are `ops_viewer`, `ops_agent` and `ops_admin` for operators, and `marketplace_viewer` and
  `marketplace_admin` for marketplace staff.
- The marketplace console has an API keys screen: create, list and revoke.
- Its Webhooks screen is the only place to register or delete an endpoint, rotate a secret or send a test event.
- Its Team screen binds and unbinds staff. When a person is unbound, it lists the API keys they created and the
  endpoints whose secret they saw, and asks the admin to revoke or rotate.
- Its Access log screen shows the marketplace's own access changes (keys, staff, webhook endpoints, suspensions), who
  and when.
- The operator console's Marketplaces screen covers creation, the fee rule, the onboarding checklist, staff, suspend
  and resume, the list of API keys with revoke, and the list of webhook endpoints with delete.
  - An operator binds an admin only when the marketplace has none. An unbind needs a reason.
  - Before a resume, it shows the keys, endpoints and staff, with what changed in the 30 days before the suspension.
- It holds no business rules.
- The operator screens include the audit trail, and the actions to offset an unmatched credit, mark an instruction as
  not paid and close an attention item.
- Test it with Playwright.

## Browser rules

This is the list of rules. Other documents refer to it. Milestone 3a tests each rule.

- The API takes no cookies. Console calls carry a bearer token (whoever holds it can use it). So cross-site request
  forgery (another site making the browser send a request as the user) does not apply.
- Cross-origin: each API host allows only its own console origin.
- Content security policy: scripts and styles come from the console's own origin only.
- Content security policy: no inline script.
- Content security policy: connections go only to the console's API host and the identity provider.
- The pages cannot be framed (`frame-ancestors 'none'`).
- Token renewal uses a refresh token that is kept in memory only.
- The refresh token is replaced at every use. This is unverified for Keycloak: milestone 3a confirms it.
- A page reload goes back through the identity provider's session.
- A script injected into the page can use the tokens while the page is open. This is the residual risk of a
  single-page app without a server-side session.
- After sign-out, an access token already issued works until it expires, up to 5 minutes.

## Consequences

- Better: end-to-end journeys can be tested through a real browser.
- Better: the console needs no application server, only something that serves static files.
- Better: a change to the API shows up in the generated client.
- Cost: a second language ecosystem and build to maintain.
- Cost: nothing is rendered on the server.
- Cost: a command that waits for step-up sits in session storage for a few minutes. It holds no secret and no token.
- Cost: a script injected into the page can use the tokens while the page is open. Inside the 5-minute step-up window
  it can run every sensitive command, more than once.
- Cost: there is no server-side session to end, so an issued access token outlives sign-out by up to 5 minutes.

## Alternatives considered

- **Next.js.** Not chosen: its server runtime means one more deployable and more memory, and an internal console does
  not need server rendering.
- **Server-rendered pages from Go.** Not chosen: there would be no generated API client, so a change to the API would
  not break the console build.
- **No console.** Not chosen: the console screens are in scope.
