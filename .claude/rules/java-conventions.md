---
paths:
  - "src/**/*.java"
---

# Java Conventions (this project)

Project-specific conventions. The generic ones (Lombok, Spring, `java.time`, Javadoc, handling
static-analysis findings) are in the user-level `~/.claude/rules/java-conventions.md`; this file
wins where they differ. Match the patterns below in new code even where modern Java would suggest
otherwise.

**Formatting is mechanical:** google-java-format (Google style: 2-space indent, 100 columns)
via Spotless. Don't hand-format. Run `mvn spotless:apply` (also in `client/`) before committing;
`mvn verify` fails on unformatted code. The one-time reformat commit is listed in
`.git-blame-ignore-revs`.

**Error Prone checks every compile** (`-Xplugin:ErrorProne` in the compiler plugin, both builds).
ERROR-level findings fail the build. Both builds have zero WARNING-level findings; keep it that
way (`mvn compile` without `-q` prints them). Generated protobuf/gRPC code is excluded. The
`--add-exports`/`--add-opens` lines in `.mvn/jvm.config` (and `client/.mvn/jvm.config`) are
required for it to run on JDK 21; don't remove them.

Background on these tools, the alternatives considered and possible next steps:
`docs/java-linters.md`.

**Layering is tested:** `ArchitectureTest` (ArchUnit) fails `mvn test` if a controller, web or
gRPC class uses a repository, a service depends on a transport, or code writes to `System.out`.
See test-conventions.md.

**Lombok and DTOs**
- DTOs (`dto/`) are Lombok classes (`@Data @Builder @NoArgsConstructor @AllArgsConstructor`),
  **not `record`s**. Response DTOs implement `Serializable`, because they are cached in Redis, and
  carry `@Schema` annotations for OpenAPI (see openapi-schema.md). `PerformerSummary` is the only
  record.
- Entities live in `model/`. For the `@Autowired(required = false)` fields used for optional
  Cassandra/Kafka beans, see dependency-injection.md; for logging, logging.md.

**Other patterns**
- Exceptions are mapped to HTTP statuses in `GlobalExceptionHandler` (see exception-handling.md).
  Thymeleaf controllers (`web/`) are the exception to "controllers don't catch": they catch
  service exceptions to turn them into flash messages (see thymeleaf-web-ui.md).
- Stored times are zone-less `LocalDateTime` in the server's zone, written as
  `LocalDateTime.now(ZoneId.systemDefault())`.
