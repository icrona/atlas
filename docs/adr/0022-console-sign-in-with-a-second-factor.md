# ADR-0022: Console sign-in with a second factor

- Status: Proposed
- Date: 2026-12-31

## Context

A stolen console account can do real damage. An operator (Atlas staff) corrects money and administers marketplaces. A
marketplace admin creates API keys, and a key controls that marketplace's money. A password alone can be phished or
reused. OWASP's multi-factor authentication cheat sheet says to require a second factor for administrative users, and
to ask for authentication again before sensitive actions.

The earlier design used Dex as the identity provider (the service that signs users in). Dex's documentation describes
no second factor for its own users, and no claim that says how the user signed in (`acr` or `amr`).

## Decision

**The identity provider owns sign-in. Atlas checks what it asserts.**

- Keycloak is the identity provider. It is open source and a CNCF incubating project.
- It owns passwords, second factors, recovery, lockout after repeated failures and sessions. Atlas stores none of them.
- Atlas depends only on standard claims (statements inside a token): `sub` (who), `acr` (how they signed in),
  `auth_time` (when), the audience and a roles claim.
- Its realm (users, clients and rules) is imported from a file in `infra/`. No credential is committed. The seed step
  creates the demo users, passwords and one-time-code secrets and writes them to a git-ignored file.
- Sign-in uses the authorisation-code flow with PKCE (a proof that protects the login code). Milestone 3a confirms PKCE
  for a public client with Keycloak.
- There are two clients: one for the marketplace console, one for the operator console. Each has only its own host as
  redirect address and web origin. A token's audience names one of them. `edge-api` requires the operator audience on
  `/ops/v1` and `/dev/v1`, and the marketplace audience on console calls to `/v1`. A test sends each to the other side.
- Grafana is a third client of its own. Its tokens are not accepted by `edge-api`.

**Every console sign-in needs a second factor.**

- A passkey (WebAuthn, a sign-in with a key held on a device) or a one-time code. Tests use one-time codes, because a
  test can compute one.
- A real deployment should require passkeys for operators. NIST SP 800-63B-4 says a one-time code is not
  phishing-resistant and WebAuthn is.
- Enrolling a factor needs an existing factor or an administrator. Milestone 3a confirms that Keycloak can be set so.
- `edge-api` checks each console request: signature, issuer, audience and expiry, then that `acr` is the one configured
  "second factor" value. Otherwise it refuses with `SECOND_FACTOR_REQUIRED`.
- It allows 30 seconds of clock difference on `exp` and `auth_time`. It refuses an `auth_time` further in the future than that.

**Sensitive actions need a fresh sign-in (step-up).**

- Sensitive: every `POST`, `PUT` and `DELETE` under `/ops/v1`. For marketplace staff: creating or revoking an API key,
  binding or unbinding staff, registering or deleting a webhook endpoint, and rotating a webhook secret.
- If `auth_time` is older than 5 minutes, `edge-api` answers 401 with `STEP_UP_REQUIRED`. The console sends the user to
  sign in again (`max_age=0`).
- Both refusals follow RFC 9470, the OAuth standard for step-up:
  `WWW-Authenticate: Bearer error="insufficient_user_authentication"`, with `acr_values` or `max_age`.

**Proof against Keycloak itself.** Milestone 3a is done only when tests with real sign-ins, not hand-made tokens, show:

- a password-only sign-in gets no accepted token;
- a password-only re-login does not satisfy step-up;
- a user with no factor enrolled cannot reach the console.

If Keycloak cannot be made to hold these, the design will say that step-up is not a control.

**The pending command during step-up.**

- The redirect reloads the page. So the console keeps the command's route, body and `Idempotency-Key`, with the user's
  subject, in session storage, for that tab, for at most 5 minutes. Only sensitive routes can be stored. It never
  keeps a token there. A command's body holds no secret.
- On return the console shows the whole route and body. Only the user's confirmation sends it, with the same key.
- It is deleted when sent, declined or expired, at sign-out, and if another subject returns.

**Tokens and sessions.**

- Access tokens live 5 minutes and are kept in memory only. Renewal and the other browser rules are in
  [ADR-0018](0018-console-as-a-react-single-page-app.md).
- Operator sessions end after 15 minutes without activity or 8 hours. Marketplace staff: 30 minutes and 12 hours.
- Signing out ends the session at the identity provider. An access token already issued works until it expires.

**Five roles.** They replace `operator` and `marketplace_staff`.

| Role | Held by | Allows |
|---|---|---|
| `ops_viewer` | An operator | Reading everything under `/ops/v1` |
| `ops_agent` | An operator | Reading, and the corrections: assign, return, offset, resolve a break, mark as not paid, close an attention item |
| `ops_admin` | An operator | Reading, marketplace administration (create, fee rule, suspend, resume, staff, revoke an API key, delete a webhook endpoint) and `/dev/v1` |
| `marketplace_viewer` | Marketplace staff | Reading their own marketplace, except API keys, staff and the access log |
| `marketplace_admin` | Marketplace staff | The same reads; API keys, staff, the access log, webhook endpoints, the test event, secret rotation and replay of deliveries |

- Correcting money and administering marketplaces are separate duties. One person may hold both.
- Operator roles come from the token. A staff member's marketplace is stored in `edge`. Who may bind whom is in
  [ADR-0014](0014-identity-tenancy-and-isolation.md).
- An operator is never marketplace staff. A token with an operator role is refused on `/v1`, whatever is bound to its
  subject.
- There is no self-registration. Creating people is the identity provider's job, outside Atlas.

**What the console may do** ([who may call what](../03-architecture.md#24-who-may-call-what)).

- The console has no route that moves a marketplace's money. Release, refund and payout exist only on the signed API.
  A `marketplace_admin` session can create an API key, and a key moves money.
- The operator console moves money only through the fixed corrections.
- API keys, staff, the access log and changes to webhook endpoints accept only a console token.
- The operator console and `/ops/v1` have their own host name, which the marketplace host does not route. This is a
  routing rule. A real deployment also restricts the network; `kind` does not.

**Records and alerts.**

- Every console command writes to the audit trail: subject, role, `acr`, `auth_time`, source address, reason, trace id.
- Sign-in events are collected with the logs.
- Alerts: five failed operator sign-ins in five minutes, a second factor added to an operator, and role grants and
  factor resets at the identity provider.

## Consequences

Better:
- A stolen password is not enough to sign in.
- A session stolen more than 5 minutes after its sign-in cannot run a sensitive command without signing in again.
- Atlas holds no password or factor. Another provider with the same claims could take Keycloak's place.

Costs:
- Step-up is a window, not an approval per command. Inside the 5 minutes, a stolen token or an injected script can run
  every sensitive command, more than once.
- A `marketplace_admin` session inside the window can create an API key, and a key moves money.
- About 750 MB more memory (an estimate; milestone 3a measures it). Keycloak's minimum is not confirmed.
- A slower start, and one more thing to configure.
- After a step-up the user has to confirm the command again.
- The identity provider runs once. If it is down, nobody can sign in to the console. The signed API is not affected.
  An `edge-api` instance that starts meanwhile refuses console requests with `IDENTITY_PROVIDER_UNAVAILABLE`.
- Keycloak needs a database of its own, on the PostgreSQL server that is already there. No Atlas service reads it.
- A one-time code can still be phished in real time.
- There is no emergency ("break-glass") operator account.

## Alternatives considered

- **Dex.** Not chosen: no second factor.
- **One-time codes built into `edge-api`.** Not chosen: authentication is not the product, and factors, recovery and
  lockout belong in one place.
- **Authelia.** Light and a certified OpenID Connect provider. Not chosen: stepping up by `acr` is not confirmed in its
  documentation, and Keycloak is the one teams most often meet. It is the fallback if memory forces a change, because
  Atlas uses only standard claims.
- **A hosted identity provider.** Not chosen: nothing here is hosted.
- **A second factor for operators only.** Not chosen: a marketplace admin can create an API key.
