# libs/go

Technical code that several Go services need
([ADR-0023](../../docs/adr/0023-shared-technical-libraries.md)). It is built from source with the service that uses it
and has no version of its own.

| Package | Does |
|---|---|
| `internaltoken` | Signs the internal token between services. The caller passes the issuer, audience, subject, role and scope. |
| `tracing` | The trace id of the current request, and trace ids on log lines. |

- No domain code: no money, no state, no role list, no allow-list.
- It imports no service and no generated contract code. The linter refuses it, and `make lint-go` proves that.
- Storing and continuing a trace context, and the event consumer, arrive with their first user.
