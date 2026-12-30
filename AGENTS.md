# Discord-Bot

## Rewrite

Read the [live spec and its child issues](https://github.com/lucasskywalker64/Discord-Bot/issues/36)
for rewrite scope, decisions, sequencing and acceptance criteria. Use one ticket
per feature PR. Build the dashboards fresh from the live spec; keep
`feat/dashboard` as historical work only, outside the implementation references.

## Branches and PRs

- Branch feature work from `develop` and open PRs back into `develop`. Reserve
  direct commits to `develop` for small, understood fixes. Fix or revert failed
  CI checks before building further work on them.
- Release through a merge PR from `develop` into protected `main` so the branches
  retain shared history. Individual feature PRs may use squash merges. Target
  critical production fixes at `main` through PRs and bring them into `develop`
  where applicable.
- Open or update the PR, report verification, and hand it back to the maintainer.
  The maintainer handles all merges. Agents must leave auto-merge disabled and
  keep PR changes on their feature branches.

## Java conventions

In Java 25 code, use `_` for intentionally unused local variables and lambda or
catch parameters, including try-with-resources variables.

## Java code intelligence

Use the Java MCP for definitions, references, compiler diagnostics and JUnit.
When IntelliJ IDEA MCP (`mcp__idea`) is available, pass the repository root as
`projectPath` for `analyze_calls`, `rename_refactoring` (`preview=true`),
`get_file_problems`/`lint_files`, and saved run configurations. Use the Maven
Wrapper for build and test verification.

## Agent skills

### Issue tracker

GitHub issues via the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Repository label mapping for triage roles. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context layout (`GLOSSARY.md`, `docs/adr/`, and `#36`). See `docs/agents/domain.md`.

### Build and test entrypoints

Run full verification through the Maven Wrapper (`./mvnw -B -ntp verify` on Unix
or `.\mvnw.cmd -B -ntp verify` on Windows), which builds both React dashboards
and runs the JUnit + Testcontainers PostgreSQL suite plus SpotBugs + FindSecBugs.
Run `./scripts/security-check.sh` for local secret, SAST, and dependency CVE
checks (also wired into `pre-commit` / `pre-push` hooks and CI).

### Sensitive paths (Tier 3 review)

Any change under these paths requires Tier 3 review (`$code-review` Security
subagent, `$blast-radius`, and maintainer line-by-line review):
`src/main/java/**/installation/**`, `src/main/java/**/dashboard/**`,
`src/main/java/**/transcript/**`, `src/main/java/**/twitch/eventsub/**`,
`src/main/java/**/youtube/YouTubeWebhook*`, `src/main/resources/db/migration/**`,
`Dockerfile`, `docker/**`, `deploy/**`, `.github/workflows/**`.

### Git worktrees

Rules for parallel agent sessions, ports, and untracked build outputs. See `docs/agents/worktrees.md`.

### Live E2E verification

Booting a disposable built JAR against ephemeral PostgreSQL and driving both dashboards. See `.agents/skills/verify-discord-bot/SKILL.md`.

### Local scratch notes

Place temporary local notes, plans, or scratch research in `docs/scratch/` (gitignored).
