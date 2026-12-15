# Java Linters and Static Analysis

This document surveys the Java linting and static-analysis tools that could apply to Event Manager,
says how well each fits this codebase, and describes the ones that are in place. It covers the
Spring Boot app and the standalone `client/` Maven build. The React frontend has its own linter,
oxlint (`npm run lint`), which isn't covered here.

## Contents

1. [What the project needs from these tools](#what-the-project-needs-from-these-tools)
2. [The tools](#the-tools)
3. [What's implemented](#whats-implemented)
4. [What was not implemented, and why](#what-was-not-implemented-and-why)
5. [Possible next steps](#possible-next-steps)

## What the project needs from these tools

Some features of the codebase shape which tools are worth having:

- **Lombok** generates constructors, getters, builders and loggers at compile time. Tools that read
  source see annotations instead of code. Tools that read bytecode see generated code they may
  flag.
- **Layering is a design rule.** REST, the Thymeleaf UI and gRPC must all go through the same
  services, and only services touch persistence (see `.claude/rules/architecture-overview.md`).
  Nothing in the compiler enforces that.
- **Concurrency and money.** Ticket reservations, purchases and the payment saga depend on row
  locks, Redis `SET NX` and async executors, which is where subtle bugs hide.
- **Generated code.** protobuf/gRPC stubs are generated into `target/generated-sources/` and
  shouldn't be linted.
- **Java 21, Maven, no CI yet.** Checks run locally through Maven, `scripts/verify.sh` and the
  git pre-commit hook.

## The tools

| Tool | Kind | What it catches | Fit for this project |
|---|---|---|---|
| **Spotless + google-java-format** | Formatter | Inconsistent formatting, unused imports | High: removes all formatting debate. **Implemented** |
| **Error Prone** (Google) | `javac` plugin | Real bugs at compile time: misused APIs, wrong `equals`, ignored results, time-zone mistakes, Javadoc errors | High: few false positives, runs on every compile. **Implemented** |
| **NullAway** (Uber) | Error Prone plugin | Possible `NullPointerException`s, using `@Nullable` annotations | Medium: valuable, but needs nullability annotations across the codebase first |
| **ArchUnit** | Test library | Architecture violations: forbidden package dependencies, misplaced classes, banned APIs | High: turns the documented layering into tests. **Implemented** |
| **SpotBugs** | Bytecode analyzer | Null dereferences, resource leaks, concurrency mistakes, bad `equals`/`hashCode` | Medium: overlaps Error Prone, flags Lombok-generated code unless configured |
| **FindSecBugs** | SpotBugs plugin | Security issues: injection, weak crypto, unsafe deserialization, hard-coded secrets | Medium: relevant to the auth, JWT and payment code |
| **Checkstyle** | Source style checker | Naming, Javadoc presence, layout, import rules | Low: google-java-format already fixes layout; the rest would need custom config |
| **PMD** | Source analyzer | Code smells: unused code, complexity, empty catch blocks, copy-paste (CPD) | Low: overlaps Error Prone and SpotBugs; noisy until tuned |
| **SonarQube / SonarCloud** | Analysis platform | Bugs, smells, security hotspots, coverage, trends over time | Medium: broadest coverage, but needs a server or account |
| **SonarLint** (SonarQube for IDE) | IDE plugin | Much of Sonar's rule set while editing | Medium: free and local; doesn't run in the build |
| **OWASP Dependency-Check** | Dependency scanner | Dependencies with known vulnerabilities (CVEs) | Medium: large dependency set (Spring, gRPC, Kafka, Cassandra drivers) |
| **GitHub Dependabot** | Dependency scanner | Same as above, with pull requests for upgrades | Medium: one YAML file; works without CI |
| **Maven Enforcer** | Build rules | Wrong Java or Maven version, conflicting dependency versions | Low-medium: would catch running on Java 24, where Lombok 1.18.32 breaks |
| **Modernizer** | Maven plugin | Legacy APIs that have modern replacements (`Date`, `Vector`, Guava duplicates) | Low: Error Prone already flags the important ones |
| **PIT** (mutation testing) | Test-quality tool | Tests that pass even when the code is broken | Low-medium: useful for the ticket state machine, but slow |

Two related tools aren't linters but often come up alongside them: **JaCoCo** measures test
coverage, and **OpenRewrite** applies automated refactorings and upgrades (for example a Spring
Boot version bump).

## What's implemented

Three tools are in place, in both Maven builds (the app and `client/`), as of 2026-12-15.

### Spotless with google-java-format (formatting)

- **Versions:** Spotless Maven plugin 3.12.0, google-java-format 2.0.0 (Google style: 2-space
  indent, 100 columns). Unused imports are removed too.
- **Configuration:** the `spotless-maven-plugin` block in `pom.xml` and `client/pom.xml`.
  Generated sources under `target/` aren't touched.
- **Running it:** `mvn spotless:apply` formats. `mvn spotless:check` runs in the `verify` phase,
  so `mvn verify` and `mvn install` fail on unformatted code. `compile`, `test` and `package`
  don't check formatting, so the Docker build doesn't either.
- **History:** the one-time reformat of all 151 files is commit `bab46e6`, listed in
  `.git-blame-ignore-revs` so `git blame` skips it. Enable that per clone with
  `git config blame.ignoreRevsFile .git-blame-ignore-revs` (GitHub does it automatically).

### Error Prone (compile-time bug checks)

- **Version:** 2.54.0, running as a `javac` plugin next to the Lombok annotation processor
  (`maven-compiler-plugin` → `annotationProcessorPaths` and `compilerArgs`).
- **Severity:** ERROR-level findings fail the compile. WARNING-level findings are printed (not with
  `mvn -q`). Both builds have **zero warnings**, and `scripts/verify.sh` fails if any appear.
- **Generated code** is skipped with `-XepDisableWarningsInGeneratedCode` and
  `-XepExcludedPaths:.*/target/generated-sources/.*`.
- **Java 21 setup:** Error Prone uses `javac` internals, so `.mvn/jvm.config` (and
  `client/.mvn/jvm.config`) adds `--add-exports`/`--add-opens` flags for `jdk.compiler`, and the
  compiler needs `-XDaddTypeAnnotationsToSymbol=true`. The `Dockerfile` copies `.mvn/` into its
  build stage; without it the image build fails with `IllegalAccessError`.
- **What it found:** 17 warnings in the existing code, all fixed:
  - `LocalDateTime.now()` without a zone (5 places). It now passes
    `ZoneId.systemDefault()`, the same behavior made explicit.
  - `java.util.Date` arithmetic in `JwtTokenProvider`. Dates now come from one `Instant`.
  - `String.split` in `RateLimitFilter`.
  - A method returning mutable and immutable maps on different paths.
  - Javadoc mistakes, an unclear `Duration`, and unused test fields.
  - Two suppressions, each with a comment: an intentional identity comparison in
    `CacheErrorHandlingConfig`, and an `@InlineMe` suggestion in the client.
- **Suppressing:** only for a genuine false positive, with `@SuppressWarnings("CheckName")` on the
  narrowest element and a comment saying why.

### ArchUnit (architecture tests)

- **Version:** `archunit-junit5` 1.5.1, test scope, app only.
- **Where:** `src/test/java/com/eventmanager/architecture/ArchitectureTest.java`, run by
  `mvn test` like any other test. It checks main classes only.
- **Rules (9):**
  - `controller`, `web` and `grpcserver` never depend on `repository` or `cassandra`.
  - Repositories are used only by `service` (and `security`, for `UserDetailsServiceImpl`).
  - `service` never depends on a transport package.
  - `model` depends on no higher layer.
  - `@RestController` classes live in `controller`, `@Controller` classes in `web`.
  - Classes named `*Exception` in `exception` extend `RuntimeException`.
  - No `System.out`/`System.err` and no `java.util.logging`.
- **Limits:** Lombok's annotations (`@Data`, `@Slf4j`) are discarded at compile time, so ArchUnit
  can't check "no `@Data` on entities". ArchUnit fails a rule whose selection matches no classes,
  so a renamed package can't make a rule pass silently.

### How they run

| When | What runs |
|---|---|
| Every `mvn compile` | Error Prone |
| `mvn test` | ArchUnit with the rest of the tests |
| `mvn verify` / `install` | Spotless check, plus the above |
| `scripts/verify.sh` | Spotless check, compile with zero Error Prone warnings allowed, affected tests plus `ArchitectureTest`; `--full` runs `mvn clean verify` in both builds |
| Every `git commit` | `scripts/verify.sh`, through `.githooks/pre-commit` (enable per clone with `git config core.hooksPath .githooks`) |

## What was not implemented, and why

- **Checkstyle:** google-java-format already handles layout. What's left (naming, Javadoc
  presence) would be a second configuration to maintain for little gain.
- **PMD:** its useful rules overlap Error Prone and SpotBugs, and the rest are style opinions that
  need tuning before they stop being noisy.
- **SpotBugs and FindSecBugs:** worthwhile, but noisier than Error Prone, and Lombok-generated
  code needs `lombok.addLombokGeneratedAnnotation = true` in a `lombok.config` to be skipped.
  Best introduced with a baseline file so existing findings don't block the build.
- **NullAway:** needs `@Nullable` annotations throughout first; enabling it now would produce
  hundreds of findings.
- **SonarQube/SonarCloud:** needs a server or account. SonarLint in the IDE gives much of the
  benefit for free.
- **Some ArchUnit rules:** "no field injection" (the optional Cassandra and Kafka beans use
  `@Autowired(required = false)` fields on purpose, see `.claude/rules/dependency-injection.md`)
  and "no generic exceptions" (`PerformerVideoEventPublisher` throws `RuntimeException`) would
  fail on today's code.

## Possible next steps

In rough order of value for effort:

1. **Dependabot:** add `.github/dependabot.yml` for Maven and npm. Upgrades arrive as pull
   requests, with no build changes.
2. **SpotBugs + FindSecBugs** with a baseline, focused on `security/`, `payment/` and the ticket
   services.
3. **Maven Enforcer** requiring Java 21, so a build on Java 24 fails with a clear message instead
   of a Lombok error.
4. **NullAway**, starting with `@NullMarked` on one package (for example `service`) and widening
   from there.
5. **CI** running `scripts/verify.sh --full` on every push, so all of the above also run on a
   clean machine.
