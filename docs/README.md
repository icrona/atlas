# Atlas documentation

**Status: design approved. Milestone 1 is built, except the part left to the owner. Milestone 2 is built. The README says what
runs, and the results of [milestone 1](handover/M1-results.md) and [milestone 2](handover/M2-results.md) say what is
proven.**

Read in this order.

| Document | What it answers | Status |
|---|---|---|
| [`00-problem.md`](00-problem.md) | What product Atlas is, for whom, and why it is hard | Design written |
| [`01-scope.md`](01-scope.md) | What is in, what is out, what is faked, and the targets it must meet | Design written |
| [`02-domain-model.md`](02-domain-model.md) | Bounded contexts, glossary, aggregates and their invariants | Design written |
| [`03-architecture.md`](03-architecture.md) | Context and container views, the hexagonal view of each core service, and running several instances | Design written |
| [`04-system-design.md`](04-system-design.md) | API, sequence flows, state machines, data model and events | Design written |
| [`05-operations-view.md`](05-operations-view.md) | How Atlas will be watched, built, released and run | Design written |
| [`06-threat-model.md`](06-threat-model.md) | What can go wrong on purpose, and the controls | Design written |
| [`07-roadmap.md`](07-roadmap.md) | Milestones and definition of done | Design written |
| [`integration-guide.md`](integration-guide.md) | For a developer at a marketplace: how to sign requests, move money, receive webhooks and handle errors | Design written |
| [`adr/`](adr/) | One file per architecture decision | Design written |
| [`spikes/`](spikes/) | Notes on short experiments that inform the design | From Phase 0 |
| [`handover/`](handover/) | The brief each milestone is built from. [Milestone 1](handover/M1.md) and [its results](handover/M1-results.md), [milestone 2](handover/M2.md) and [its results](handover/M2-results.md), milestone 3a in two parts: [the money path](handover/M3a-1.md) and [people and the consoles](handover/M3a-2.md) | From milestone 1 |
| `deep-dives/` | Walkthroughs of the hard problems, with measurements. [The hot account](deep-dives/hot-accounts.md) | From milestone 2 |
| [`postmortems/`](postmortems/README.md) | Write-ups of the game days (scripted failure drills). [The reversed lock order](postmortems/2027-01-02-reversed-lock-order.md) | From milestone 2 |
