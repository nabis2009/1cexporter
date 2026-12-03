# Domain Docs

How the engineering skills should consume this repo's domain documentation when exploring the codebase.

This repo is **single-context**: one `GLOSSARY.md` and one `docs/adr/` at the root, shared by
all nine Maven modules. The domain (event log items, spill buffer, cursors, storage backends)
runs across module boundaries rather than being partitioned by them.

## Before exploring, read these

- **`GLOSSARY.md`** at the repo root.
- **`docs/adr/`**: read ADRs that touch the area you're about to work in.

If any of these files don't exist, **proceed silently**. Don't flag their absence; don't suggest creating them upfront. The `/domain-modeling` skill (reached via `/grill-with-docs` and `/improve-codebase-architecture`) creates them lazily when terms or decisions actually get resolved.

## File structure

```
/
├── GLOSSARY.md
├── docs/adr/
│   ├── 0001-....md
│   └── 0002-....md
├── onec-log-core/
├── onec-log-parser/
├── onec-log-converter/
├── onec-log-exporter/
├── onec-log-manager/
├── onec-log-spring-boot-starter/
├── onec-log-server/
├── onec-log-cli/
└── onec-log-testkit/
```

If module vocabularies ever genuinely diverge, this can be promoted to a multi-context
layout: a root `GLOSSARY-MAP.md` pointing at a per-module `GLOSSARY.md`, with module-scoped
`docs/adr/` directories alongside them. Not needed today.

## Existing docs

`GLOSSARY.md` and `docs/adr/` exist. Related prose also lives in `docs/ARCHITECTURE.md`,
`docs/EXTENSION_POINTS.md` and `docs/design/`; read those for background, but `GLOSSARY.md` is the
glossary of record and ADRs are the record of decisions.

## Canonical ownership of rules

A behavioral rule lives in **one** canonical place — an ADR under `docs/adr/`. Every other document
references it by ID (`ADR-NNNN`) and paraphrases at most one sentence:

| Surface | Owns | References ADR |
|---|---|---|
| `docs/adr/NNNN-*.md` | Canonical behavioral rule, rationale, trade-offs | — (append-only after merge) |
| `GLOSSARY.md` | Domain term definition and avoided synonyms | `ADR-NNNN` |
| `docs/RUNBOOKS.md` | Operator symptoms and recovery actions | `ADR-NNNN` |
| `docs/CONFIGURATION.md` | Property semantics, defaults, units | `ADR-NNNN` |
| `docs/ARCHITECTURE.md` | Component overview and data flow | `ADR-NNNN` |
| Javadoc | Class / method contract | `ADR-NNNN` (when relevant) |
| `AGENTS.md` | Map of modules, commands, pointers (no behavioral rules) | ADR list per module |

Do not mass-rewrite older copies all at once; trim duplicate explanations down to a one-line
reference when you next change that rule.

## Use the glossary's vocabulary

When your output names a domain concept (in an issue title, a refactor proposal, a hypothesis, a test name), use the term as defined in `GLOSSARY.md`. Don't drift to synonyms the glossary explicitly avoids.

If the concept you need isn't in the glossary yet, that's a signal: either you're inventing language the project doesn't use (reconsider) or there's a real gap (note it for `/domain-modeling`).

## Flag ADR conflicts

If your output contradicts an existing ADR, surface it explicitly rather than silently overriding:

> _Contradicts ADR-0007 (event-sourced orders), but worth reopening because…_
