---
paths:
  - "src/**/*.java"
---

# Java Conventions

These are the patterns the existing code follows. Match them in new code even where modern Java
would suggest otherwise.

**Formatting is mechanical:** google-java-format (Google style: 2-space indent, 100 columns)
via Spotless. Don't hand-format. Run `mvn spotless:apply` (also in `client/`) before committing;
`mvn verify` fails on unformatted code. The one-time reformat commit is listed in
`.git-blame-ignore-revs`.

**Error Prone checks every compile** (`-Xplugin:ErrorProne` in the compiler plugin, both builds).
ERROR-level findings fail the build; don't silence them, fix them. Both builds have zero
WARNING-level findings; keep it that way (`mvn compile` without `-q` prints them). Suppress a false positive with
`@SuppressWarnings("CheckName")` on the narrowest element, with a comment saying why. Generated
protobuf/gRPC code is excluded. The `--add-exports`/`--add-opens` lines in `.mvn/jvm.config`
(and `client/.mvn/jvm.config`) are required for it to run on JDK 21; don't remove them.

**Layering is tested:** `ArchitectureTest` (ArchUnit) fails `mvn test` if a controller, web or
gRPC class uses a repository, a service depends on a transport, or code writes to `System.out`.
See test-conventions.md.

**Lombok, not hand-written boilerplate**
- JPA entities (`model/`) use `@Getter`/`@Setter`, **never `@Data`**. `@Data`'s
  `equals`/`hashCode`/`toString` would walk lazy associations.
- DTOs (`dto/`) are Lombok classes (`@Data @Builder @NoArgsConstructor @AllArgsConstructor`),
  **not `record`s**. Response DTOs implement `Serializable`, because they are cached in Redis, and
  carry `@Schema` annotations for OpenAPI (see openapi-schema.md). `PerformerSummary` is the only
  record.
- Dependencies use `@RequiredArgsConstructor` with `private final` fields (see
  dependency-injection.md for the exceptions).
- Logging uses `@Slf4j` (`log.info(...)`), never `LoggerFactory.getLogger` (see logging.md).

**Other patterns**
- Request DTOs validate with `jakarta.validation` annotations (`@NotBlank`, `@Size`, …), and
  controllers take them with `@Valid`.
- Custom exceptions extend `RuntimeException` and are mapped to HTTP statuses in one place (see
  exception-handling.md). REST controllers don't catch them; Thymeleaf controllers (`web/`) do catch them, to turn errors into flash messages (see thymeleaf-web-ui.md).
- Read-only service methods use `@Transactional(readOnly = true)`.
- Explicit types rather than `var`; no `final` on parameters or locals.
- Public service methods have Javadoc stating behavior, state transitions and the exceptions they
  throw. Update it whenever behavior changes.
