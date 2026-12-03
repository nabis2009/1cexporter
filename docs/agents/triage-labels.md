# Triage Labels

The skills speak in terms of five canonical triage roles. This file maps those roles to the actual label strings used in this repo's issue tracker.

| Label in mattpocock/skills | Label in our tracker | Meaning                                  |
| -------------------------- | -------------------- | ---------------------------------------- |
| `needs-triage`             | `needs-triage`       | Maintainer needs to evaluate this issue  |
| `needs-info`               | `needs-info`         | Waiting on reporter for more information |
| `ready-for-agent`          | `ready-for-agent`    | Fully specified, ready for an AFK agent  |
| `ready-for-human`          | `ready-for-human`    | Requires human implementation            |
| `wontfix`                  | `wontfix`            | Will not be actioned                     |

When a skill mentions a role (e.g. "apply the AFK-ready triage label"), use the corresponding label string from this table.

Edit the right-hand column to match whatever vocabulary you actually use.

## Notes for this repo

- **Only `needs-triage` exists in `onec/1cexporter` so far** (created 2026-09-24 for #103). The
  first skill that needs any of the other four must create it with `mcp__gitlab__create_label`
  (`name`, `color`) before applying it; `mcp__gitlab__update_issue` fails on an unknown label.
- They are deliberately **unprefixed**. The project already uses GitLab scoped labels
  (`type::`, `severity::`, `module::`), which are mutually exclusive within their scope.
  Keeping triage labels flat means a triage state never evicts a `type::` or `severity::`
  label, and vice versa.
- Remember that `update_issue` **replaces** the whole label array — read the issue's current
  labels first and send the full desired set, or you will silently drop `module::*` and
  `severity::*` labels. See `issue-tracker.md`.
