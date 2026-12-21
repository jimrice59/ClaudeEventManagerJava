---
name: verify
description: Verify a change before committing. Run after any change to Java, proto, pom, application*.yml, client/, frontend/, docker or k6 files, and always before git commit. Runs scripts/verify.sh, fixes what it finds, and checks the docs were updated.
---

# Verify a change

`scripts/verify.sh` looks at what changed since `HEAD` (staged, unstaged and untracked) and runs
only the checks those files need. The `.githooks/pre-commit` hook runs the same script, so a
commit fails anyway if this is skipped.

## 1. Run the script

```bash
scripts/verify.sh            # default: checks for the changed files
scripts/verify.sh --full     # everything: mvn clean verify in both builds, frontend, docker, k6
scripts/verify.sh --live     # also rebuild the app container, wait for health, run k6 smoke
```

Use `--full` when the change touches security (`security/`, `SecurityConfig`, JWT, OAuth2),
transactions or locking, ticket state transitions, Redis holds, the payment flow, `pom.xml`, or
code shared by many classes (`model/`, `dto/`, `exception/`). Use `--live` when it changes
`docker-compose.yml`, the `Dockerfile`, `application.yml` defaults or startup behavior. Give the
command a long timeout (10 minutes): `--full` runs about 200 tests.

What the default run does per changed file type:

| Changed | Checks |
|---|---|
| `src/**/*.java`, `*.proto`, `pom.xml`, `.mvn/`, `api-specs/` | `spotless:check`; compile with Error Prone (zero warnings allowed); the affected tests plus `ArchitectureTest` (all tests if `pom.xml`, `.mvn/`, an OpenAPI spec under `api-specs/` or a test helper changed, or more than 15 classes are affected) |
| `src/main/resources/application*.yml` | `ApplicationYamlStructureTest` and the context-load test |
| `client/**` | `mvn verify` in `client/` |
| `frontend/**` | `npm run lint`, `npm run build` (includes `tsc`) |
| `docker-compose.yml`, `Dockerfile`, `monitoring/` | `docker compose config -q` |
| `Dockerfile`, `.dockerignore`, `pom.xml`, `.mvn/`, `api-specs/` | `docker compose build app` (builds the image only; the running container is untouched) |
| `loadtest/k6/**` | `k6 inspect` on each script |

Affected tests are `<Class>Test`, `<Class>IntegrationTest`, every test whose source mentions the
changed class, and the extra mappings in `scripts/verify-test-map.txt`.

## 2. Fix every failure

- Read the failure lines it prints. The full logs are in `.verify-logs/<check>.log`.
- **Formatting:** run `mvn spotless:apply` (or `-f client/pom.xml`), then re-run the script.
- **Error Prone warning:** fix the code. Suppress only a genuine false positive, with
  `@SuppressWarnings("CheckName")` on the narrowest element and a comment saying why.
- **Test failure:** decide whether the code or the test is wrong. Never weaken an assertion, a
  k6 threshold or an `ArchitectureTest` rule just to get a pass. If the behavior change is
  intended, update the test and say so in the report.
- If the script prints `note: no test covers changed class(es)`, add a test when the change has
  logic worth testing, or a line in `scripts/verify-test-map.txt` when an existing test already
  covers it indirectly.
- Re-run until it passes.

## 3. Check the docs

If the change affects endpoints, request flow, behavior or configuration, confirm the same change
set updates `.claude/rules/architecture-overview.md`, `docs/design-document.md`,
`docs/recent-changes.md` (current month, newest first), the scoped `.claude/rules/` file for the
changed code, and the `@Operation` text and Javadoc on changed endpoints and methods.

## 4. Report

List the checks that ran and their result, what you fixed, and anything skipped (for example
"Docker not running, compose check skipped"). Don't say a change is verified if a check failed or
was skipped.
