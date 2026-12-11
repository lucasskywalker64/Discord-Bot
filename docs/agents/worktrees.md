# Git worktrees

Rules for parallel agent sessions running in separate Git worktrees.

## Untracked build outputs

Fresh worktrees contain only tracked files; `frontend/node_modules/` and
`target/` (including compiled classes, packaged JARs, and `target/frontend-tools/`)
are absent. Run `./mvnw -B -ntp verify` (or `npm ci --prefix frontend` for
standalone frontend commands) so `frontend-maven-plugin` populates both.

## Live servers and disposable databases

Default runtime ports are host-global:
- Public listener (`SERVER_PORT`): `8080`
- Private admin listener (`INSTALLATION_ADMIN_PORT`): `8081`
- Local IntelliJ dev Compose PostgreSQL (`.idea/discord-bot-dev.compose.yml`): `127.0.0.1:55433` with fixed project name `discord-bot-dev`

When running live servers or E2E databases concurrently across worktrees, pick
distinct ports and container or Compose project names:

```bash
docker run -d --rm --name discord-bot-pg-wt1 -p 127.0.0.1:0:5432 \
  -e POSTGRES_DB=discord_bot_e2e -e POSTGRES_USER=discord -e POSTGRES_PASSWORD=discord \
  postgres:17-alpine
```

Then pass non-colliding `SERVER_PORT` and `INSTALLATION_ADMIN_PORT` (or `0` for
ephemeral ports) when starting Spring Boot, and pass `--port <port>` when
running Vite (`npm run dev --prefix frontend -- --port 5174`).

## Host-global vs parallel-safe targets

- **Safe in parallel worktrees:** `./mvnw -B -ntp verify`, targeted
  `./mvnw -B -ntp test -Dtest=...`, `npm run check --prefix frontend`, and
  `npm run build --prefix frontend`. Testcontainers assigns ephemeral host ports
  to PostgreSQL containers, and integration tests bind `--server.port=0` and
  `--installation.admin.port=0`.
- **Avoid running concurrently across worktrees:** `.idea/discord-bot-dev.compose.yml`
  (hardcodes container/project name `discord-bot-dev`, persistent volume, and
  host port `55433`).

## Language servers

Verify Java MCP and IntelliJ IDEA MCP (`projectPath`) point at the active
worktree root before relying on diagnostics, symbol lookups, or refactorings.
