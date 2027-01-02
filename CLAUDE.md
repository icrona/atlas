# Atlas: rules for any Claude session in this repo

## What this is
A public showcase: a payments platform with a double-entry ledger at its core, in Java and Go. Read `README.md`, then
`docs/README.md`.

## Hard rules
- **This repo is public.** Never commit secrets, tokens, `.env` files, personal contact details or machine paths.
- **Nothing from any employer.** No code, data, tickets, names, schemas or private notes. Generic patterns only.
- **Identity.** Commit and use GitHub as `icrona` only. The repo-local git identity is already set: do not change it,
  and do not switch the machine's active `gh` account.
- **Outward actions need the owner.** Do not create the remote, push, tag or release unless the owner asks in this
  session.
- **Learning material about the owner stays out.** Interview drills, exercise hints and solutions, and personal notes
  belong in the separate private repo, never here.

## How work flows
- Phase 0 (design) lives in `docs/`. No application code before the owner approves the design.
- Every milestone is built from a brief in `docs/handover/Mx.md`: goal, contracts, acceptance tests, out of scope. If
  the brief and the code disagree, stop and ask.
- Work lands through small, single-purpose pull requests with green checks.
- A decision that changes the architecture gets an ADR in `docs/adr/`: next number, status, context, decision,
  consequences, alternatives rejected.
- Diagrams are Mermaid inside Markdown, so they render on GitHub.
- Use the words in `docs/02-domain-model.md` (the glossary) for names in code, APIs and events.

## Model use
- The main session runs on the most capable model and only plans, decides, reads reports and merges.
- Everything else is delegated to the cheapest model that can do it. This saves usage. Do not ask the owner again.
- Design, milestone briefs and gate reviews: the most capable model.
- Building from a brief and routine reviews: a mid-tier model.
- Lookups, version checks and mechanical checks: the smallest model.
- Check versions and vendor terms against current documentation, not from memory.

## Writing
Plain, short sentences. One idea per bullet. No marketing language.
