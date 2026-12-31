# ADR-0018: Console as a React single-page app

- Status: Accepted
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
- It logs in with OpenID Connect, using the authorisation-code flow with PKCE (a safeguard for apps that cannot keep a
  secret).
- It holds no business rules.
- Test it with Playwright.

## Consequences

- Better: end-to-end journeys can be tested through a real browser.
- Better: there is no server runtime to deploy for the console.
- Better: a change to the API shows up in the generated client.
- Cost: a second language ecosystem and build to maintain.
- Cost: nothing is rendered on the server.

## Alternatives considered

- **Next.js.** Not chosen: its server runtime means one more deployable and more memory, and an internal console does
  not need server rendering.
- **Server-rendered pages from Go.** Not chosen: a weaker end-to-end story.
- **No console.** Not chosen: the console screens are in scope.
