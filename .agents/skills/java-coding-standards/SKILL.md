---
name: java-coding-standards
description: "Java 25 and Spring Boot coding standards for Discord-Bot: naming, immutability, Optional usage, streams, constructor DI, exceptions, generics, feature-based package layout, logging, configuration, and Spring Boot 4 testing. Use when writing or reviewing Java code in Discord-Bot."
---

# Java Coding Standards

Standards for readable, maintainable Java 25 code in Spring Boot services.

## Core Principles

- Prefer clarity over cleverness.
- Immutable by default; minimize shared mutable state.
- Fail fast with meaningful exceptions.
- Use `_` for intentionally unused local variables, lambda parameters, and catch or try-with-resources variables (Java 25).

## Naming

```java
// PASS: Classes and records use PascalCase; REST controllers use *Controller
public class GuildSettingsService {}
public record GuildSummary(long id, String name) {}
public class GuildSettingsController {}

// PASS: Methods and fields use camelCase; constants use UPPER_SNAKE_CASE
private static final int MAX_PAGE_SIZE = 100;
private final GuildSettingsRepository guildSettingsRepository;
public Optional<GuildSummary> findByGuildId(long guildId) {}
```

## Immutability

```java
// PASS: Favor records and final fields
public record GuildSettingsDto(long guildId, String prefix, boolean enabled) {}

public class GuildSnapshot {
  private final long guildId;
  private final String name;
  // getters only, no setters
}
```

## Optional Usage

```java
// PASS: Return Optional from find* methods and transform with map/flatMap/orElseThrow
Optional<GuildSettings> settings = guildSettingsRepository.findByGuildId(guildId);
return settings
    .map(GuildSettingsResponse::from)
    .orElseThrow(() -> new GuildNotFoundException(guildId));
```

## Streams Best Practices

```java
// PASS: Keep stream pipelines short; prefer loops over nested or complex streams
List<String> names = guilds.stream()
    .map(GuildSummary::name)
    .filter(Objects::nonNull)
    .toList();
```

## Dependency Injection

```java
// PASS: Constructor injection with private final fields
@Service
public class GuildSettingsService {
  private final GuildSettingsRepository repository;

  public GuildSettingsService(GuildSettingsRepository repository) {
    this.repository = repository;
  }
}

// FAIL: Field injection with @Autowired
@Autowired
private GuildSettingsRepository repository;
```

## Exceptions

- Use unchecked exceptions for domain errors; wrap technical exceptions with context.
- Create domain-specific exceptions (such as `GuildNotFoundException`) and map them centrally with `@RestControllerAdvice` and `@ExceptionHandler`.
- Avoid broad `catch (Exception ex)` unless translating, logging, or rethrowing at a boundary; never swallow exceptions silently.

## Generics and Type Safety

- Avoid raw types; declare generic parameters.
- Prefer bounded generics for reusable utilities.

## Project Structure

Organize code by feature/domain (matching `Discord-Bot` and `java-springboot`), not by technical layer:

```text
src/main/java/com/github/lucasskywalker64/
  commands/
  dashboard/
  discord/
  guild/
  installation/
src/main/resources/
  application.yml
  db/migration/
src/test/java/... (mirrors main)
```

## Formatting and Style

- Follow the repository's indentation consistently.
- One public top-level type per file.
- Keep methods short and focused; extract helpers.
- Order members: constants, fields, constructors, public methods, protected, private.

## Code Smells to Avoid

- Long parameter lists -> use DTOs or records
- Deep nesting -> early returns
- Magic numbers -> named constants
- Static mutable state -> dependency injection
- Silent catch blocks -> log and act or rethrow
- Unbounded DB reads or missing transaction timeouts on external-facing service calls

## Logging

```java
private static final Logger log = LoggerFactory.getLogger(GuildSettingsService.class);
log.info("update_guild_settings guildId={}", guildId);
log.error("failed_update_guild_settings guildId={}", guildId, ex);
```

## Null Handling and Wire Boundaries

- Accept `@Nullable` only when unavoidable; otherwise treat values as non-null.
- Use Bean Validation (`@Valid`, `@NotNull`, `@NotBlank`) on API inputs.
- At JSON/wire boundaries (such as Discord API payloads), use boxed wrappers (`Integer`, `Boolean`) or explicit defaults for optional fields so omitted properties do not fail Jackson deserialization.

## Configuration

```java
@ConfigurationProperties(prefix = "bot.installation")
public record InstallationProperties(Duration requestTimeout, int maxRetries) {}
```

## Testing Expectations

- JUnit Jupiter + AssertJ/Mockito matching existing tests; deterministic tests with no hidden sleeps.
- `@WebMvcTest` for controller slices, `@DataJpaTest` for repository slices, `@SpringBootTest` + Testcontainers for full integration tests.
- Use `@MockitoBean` (Spring Boot 3.4+ / 4.x), not deprecated `@MockBean`, when replacing beans in a Spring test context.

```java
@WebMvcTest(GuildSettingsController.class)
class GuildSettingsControllerTest {
  @Autowired MockMvc mockMvc;
  @MockitoBean GuildSettingsService guildSettingsService;
}
```
