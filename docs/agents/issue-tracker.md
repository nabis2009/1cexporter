# Issue tracker: GitLab (via MCP)

Issues and specs for this repo live as GitLab issues in **`onec/1cexporter`**
(self-hosted: `git.chickenandegg.ru`). Drive them with the `gitlab` MCP server
(`mcp__gitlab__*`), not the `glab` CLI — `glab` is not installed here.

Every call takes `project_id: "onec/1cexporter"`. GitLab calls issue comments
**notes** and PRs **merge requests (MRs)**; issues and MRs are numbered separately,
so `#42` is unambiguous once you know the surface.

## Conventions

- **Create**: `create_issue` — `title`, `description`, `labels` (array of strings).
- **Read**: `get_issue` (`issue_iid`), plus `list_issue_discussions` for the comment thread.
- **List**: `list_issues` — ⚠️ defaults to `scope: "created_by_me"`. **Always pass
  `scope: "all"`** for triage, plus `state: "opened"` and `labels: [...]` as needed.
- **Comment**: `create_issue_note` — `issue_iid`, `body`. Pass `discussion_id` to reply in-thread.
- **Labels**: `update_issue` with `labels`. ⚠️ This **replaces the entire label set** —
  there is no add/remove. To change one label, `get_issue` first, then send the full
  desired array. Create a missing label with `create_label` (`name`, `color`).
- **Close**: `update_issue` with `state_event: "close"`. Post the explanation first via
  `create_issue_note`, then close.
- **Description edits**: prefer `update_issue_description_patch` for a targeted change;
  it avoids resending the whole body.
- `update_issue` returns a slim confirmation; pass `full_response: true` for the full object.

## Merge requests as a triage surface

**MRs as a request surface: no.** _(Set to `yes` if this repo treats external merge
requests as feature requests; `/triage` reads this flag.)_

When set to `yes`, MRs run through the same labels and states via
`list_merge_requests` / `get_merge_request` / `get_merge_request_diffs` /
`create_merge_request_note` / `update_merge_request`.

## When a skill says "publish to the issue tracker"

Create a GitLab issue with `create_issue`.

## When a skill says "fetch the relevant ticket"

`get_issue` + `list_issue_discussions`.

## Wayfinding operations

Used by `/wayfinder`. The **map** is a single issue with **child** issues as tickets.

- **Map**: an issue labelled `wayfinder:map` holding Notes / Decisions-so-far / Fog.
- **Child ticket**: an issue with `Part of #<map>` at the top of its description and a
  `wayfinder:<type>` label (`research`/`prototype`/`grilling`/`task`).
- **Blocking**: `create_issue_link` with `link_type: "is_blocked_by"` — the canonical,
  UI-visible representation. Native blocking links are a Premium/Ultimate feature; if the
  call is rejected on this tier, fall back to `relates_to` plus a `Blocked by: #<n>, #<n>`
  line at the top of the description. A ticket is unblocked when every blocker is closed.
- **Frontier query**: `list_issues` (`scope: "all"`, `state: "opened"`) scoped to the map's
  children; drop any with an open blocker (`list_issue_links`) or an assignee; first in map
  order wins.
- **Claim**: `update_issue` with `assignee_ids` — the session's first write.
- **Resolve**: `create_issue_note` with the answer, `update_issue` `state_event: "close"`,
  then append a context pointer (gist + link) to the map's Decisions-so-far.

## Ловушки GitLab MCP

Проверенные особенности MCP-сервера `gitlab` в этом проекте (ретро `#165`, Q16):

- **`list_issue_discussions` возвращает `{items:[…]}`**, а `id` внутри заметок — **строки**,
  не числа. Рабочий фильтр `jmespath` по id заметки:
  ```
  items[].notes[] | [?to_string(id)=='N']
  ```
- **Quick action `/relate #N`** в заметке возвращает ложную ошибку инструмента, хотя связь
  обычно создаётся — сверяйте результат по системной заметке в issue или используйте
  `create_issue_link`.
- **`create_issue_link` живёт в наборе инструментов `issues`**, а инструменты пайплайнов —
  в `pipelines`.
- **`GITLAB_TOOLSETS=core,issues,labels,pipelines`**: явный список **заменяет** `core`,
  а не дополняет его; опускать `core` нельзя, иначе пропадут базовые инструменты.
