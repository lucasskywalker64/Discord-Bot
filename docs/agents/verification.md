# Verification

## Rewrite on `develop`

Use Java 25. The Maven Wrapper pins Maven 3.9.16 and checks its distribution
checksum. The Spring Boot 4.1.2 parent pins the build plugins.

- Run full verification with `./mvnw -B -ntp verify` on Unix or
  `.\mvnw.cmd -B -ntp verify` on Windows. This installs the pinned Node 24
  runtime via `frontend-maven-plugin`, runs `npm ci` and `npm run build`
  (`tsc --noEmit` plus both Vite dashboard builds into
  `target/classes/static/{admin,dashboard}`), executes the JUnit + Testcontainers
  PostgreSQL test suite (applying real Flyway migrations and Hibernate schema
  validation), and packages the executable JAR.
- A Docker-compatible runtime must be available for Testcontainers PostgreSQL
  tests.
- Run a targeted Java test class or method with:
  `./mvnw -B -ntp test -q -Dstyle.color=never -Dtest="LocalAdminHttpTest#methodName"`
- Check frontend TypeScript types without a full Maven build via
  `npm run check --prefix frontend` (after `npm ci --prefix frontend`).
- Keep external service calls behind test boundaries so verification does not
  require Discord, Twitch, YouTube, or S3 production credentials.
- For booting the packaged JAR against a disposable PostgreSQL container and
  running HTTP or Playwright E2E checks, see `docs/agents/e2e.md`.
- GitHub Actions runs path-gated verification in `.github/workflows/verify.yml`
  on pushes to `develop` and `main` and on PRs into `develop` or `main`,
  reporting a single `ci-passed` gate job. Require `ci-passed` on `main` at
  cutover once `develop` merges into `main`.

## Legacy application on `main`

The frozen legacy build on `main` targets Java 21 and has no Maven Wrapper,
test suite, or CI workflow. Do not report a planned command or an empty test
run as verification of application behavior.

Startup loads `bot_files/.env` and opens `bot_files/bot.db`. Starting the legacy
bot connects to live integrations and schedules work. For verification against
legacy behavior, use isolated test fixtures and temporary state rather than
production data or credentials.

Use Java MCP for symbol navigation and diagnostics when it is ready. If it
reports an unavailable JDK, record that limitation and use `ast-grep` for
structural searches. A language-server failure is not compiler feedback.
