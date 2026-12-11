# Issue tracker: GitHub

Specs and tickets live in `lucasskywalker64/Discord-Bot` on GitHub.
Use `gh` with `--repo lucasskywalker64/Discord-Bot` for issue and PR operations.

## Operations

- Read an issue with `gh issue view <number> --repo lucasskywalker64/Discord-Bot --json number,title,body,labels,comments`.
- List issues with `gh issue list --repo lucasskywalker64/Discord-Bot --state open --json number,title,labels`.
- When a skill says to publish a spec or ticket, create a GitHub issue.
  Search existing issues first. Write multiline bodies to a temporary UTF-8
  file and pass `--body-file` when creating or updating an issue or PR.
- Create one issue per complete, testable feature slice. Record acceptance
  criteria and link the relevant decisions; keep unresolved design questions
  visible rather than treating them as accepted decisions.
- Keep rewrite scope and shared decisions in #36 and implementation contracts
  in its child issues. Close a design-only issue once its decision is recorded
  and the dependent tickets link to it.
- Use native sub-issues for a spec's child tickets and native blocking
  dependencies for prerequisites. If the repository does not support these
  relationships, use `Part of #<parent>` and `Blocked by: #<number>` in the
  issue body.
- For work targeting `develop`, a prerequisite is satisfied if it is closed or
  carries `status: fixed-in-dev` and its implementation remains in `develop`.
  Read blocker states and labels before claiming work. GitHub's native dependency
  display can still show an open prerequisite; use this integration-ready rule.
- Feature PR descriptions name each resolved issue explicitly, for example
  `Fixes #43`. Repeat the closing keyword for every issue. Same-repository PRs
  merged into `develop` label each referenced open issue `status: fixed-in-dev`.
  The workflow reads the PR description. Apply the label manually for a merged
  fork PR. Leave implementation issues open on `develop`.
- Release PR descriptions list delivered issues with closing keywords, repeating
  the keyword for each issue. GitHub closes them when the PR merges into `main`.
  PR-description keywords targeting `develop` do not automatically carry forward;
  preserve explicit closing references in the release PR body or merged commits.
- For a direct `develop` fix without a PR, apply `status: fixed-in-dev` after
  verification. Remove it if the fix is reverted. Issue closure tracks arrival
  on `main`, not image publication or the administrator's running version.

## Triage

Use `docs/agents/triage-labels.md` when a skill names a triage role.
PRs as a request surface: no.

GitHub shares one number space across issues and PRs, so a bare `#42` may be
either: resolve with `gh pr view 42` and fall back to `gh issue view 42`.

## Wayfinding operations

Used by `/wayfinder`. The **map** is a single issue with **child** issues as tickets.

- **Map**: a single issue labelled `wayfinder:map`, holding the Notes / Decisions-so-far / Fog body (`gh issue create --label wayfinder:map`).
- **Child ticket**: linked to the map as a GitHub sub-issue (`gh api --method POST repos/lucasskywalker64/Discord-Bot/issues/<map>/sub_issues -F sub_issue_id=<child-db-id>`). Where sub-issues are not enabled, add the child to a task list in the map body and put `Part of #<map>` at the top of the child body. Labels: `wayfinder:<type>` (`research`/`prototype`/`grilling`/`task`). Once claimed, assign the ticket to the driving dev.
- **Blocking**: GitHub native issue dependencies. Add an edge with `gh api --method POST repos/lucasskywalker64/Discord-Bot/issues/<child>/dependencies/blocked_by -F issue_id=<blocker-db-id>`, where `<blocker-db-id>` is the blocker's numeric database id (`gh api repos/lucasskywalker64/Discord-Bot/issues/<n> --jq .id`, not `#number` or `node_id`). GitHub reports `issue_dependencies_summary.blocked_by` (open blockers only); on `develop`, also check whether any open blocker carries `status: fixed-in-dev` per the integration-ready rule above.
- **Frontier query**: list open unassigned sub-issues with no open blocker in map order:
  `gh api --paginate repos/lucasskywalker64/Discord-Bot/issues/<map>/sub_issues --jq '.[] | select(.state == "open" and (.assignees | length) == 0 and .issue_dependencies_summary.blocked_by == 0) | "#\(.number) \(.title)"'`
- **Claim**: `gh issue edit <n> --add-assignee @me`, the session's first write.
- **Resolve**: `gh issue comment <n> --body "<answer>"`, then `gh issue close <n>`, then append a context pointer (gist + link) to the map's Decisions-so-far.
