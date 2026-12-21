#!/usr/bin/env bash
# Verifies the current change before it's committed: runs only the checks that the changed files
# need (formatting, compile + Error Prone, the affected tests, client, frontend, docker, k6).
#
#   scripts/verify.sh           checks for files changed since HEAD (staged, unstaged, untracked)
#   scripts/verify.sh --full    every check, the full test suite (mvn clean verify) in both builds
#   scripts/verify.sh --live    also rebuild the app container, wait for health, run the k6 smoke test
#
# Prints one PASS/FAIL/SKIP line per check, with the tail of the log for failures, and exits
# non-zero if anything failed. Full logs go to $VERIFY_LOG_DIR (default: .verify-logs/, git-ignored).
# Works with macOS's bash 3.2.
set -o pipefail

FULL=false
LIVE=false
for arg in "$@"; do
  case "$arg" in
    --full) FULL=true ;;
    --live) LIVE=true ;;
    -h|--help) sed -n '2,11p' "$0"; exit 0 ;;
    *) echo "unknown option: $arg (use --full, --live)" >&2; exit 2 ;;
  esac
done

ROOT="$(git rev-parse --show-toplevel)" || exit 2
cd "$ROOT" || exit 2
LOG_DIR="${VERIFY_LOG_DIR:-$ROOT/.verify-logs}" # not target/: mvn clean would delete it mid-run
mkdir -p "$LOG_DIR"

# --- Toolchain: Lombok 1.18.32 needs Java 21 (see .claude/rules/build-and-run.md) ---------------
JDK21=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home
if [[ -z "${JAVA_HOME:-}" || "$("${JAVA_HOME}/bin/java" -version 2>&1 | head -1)" != *'"21'* ]]; then
  [[ -d "$JDK21" ]] && export JAVA_HOME="$JDK21"
fi
MVN="$(command -v mvn || true)"
[[ -z "$MVN" && -x "$HOME/.sdkman/candidates/maven/current/bin/mvn" ]] && MVN="$HOME/.sdkman/candidates/maven/current/bin/mvn"

# --- Output helpers -------------------------------------------------------------------------------
FAILED=0
RESULTS=""
record() { # status name detail
  RESULTS="${RESULTS}$(printf '%-5s %s%s' "$1" "$2" "${3:+  ($3)}")"$'\n'
  [[ "$1" == FAIL ]] && FAILED=$((FAILED + 1))
}
# run_check <name> <log-file-stem> <command...>: runs the command, records PASS/FAIL.
run_check() {
  local name="$1" log="$LOG_DIR/$2.log"
  shift 2
  printf '… %s\n' "$name"
  if "$@" >"$log" 2>&1; then
    record PASS "$name"
    return 0
  fi
  record FAIL "$name" "log: ${log#$ROOT/}"
  echo "----- $name failed; last 40 lines of ${log#$ROOT/} -----"
  grep -E 'ERROR|FAIL|Tests run:.*(Failures: [1-9]|Errors: [1-9])|error|✗' "$log" | head -40 \
    || tail -40 "$log"
  echo "-----"
  return 1
}
skip() { record SKIP "$1" "$2"; }
# Error Prone warnings look like "[WARNING] /path/Foo.java:[12,5] [CheckName] message"; javac's own
# lint categories ([deprecation], [unchecked], ...) are lower-case and not counted.
check_error_prone() { # name log
  local count
  count=$(grep -cE '\.java:\[[0-9]+,[0-9]+\] \[[A-Z][A-Za-z]*\]' "$2" 2>/dev/null)
  if [[ "${count:-0}" -eq 0 ]]; then
    record PASS "$1"
  else
    record FAIL "$1" "$count warning(s); the build must have none"
    grep -E '\.java:\[[0-9]+,[0-9]+\] \[[A-Z][A-Za-z]*\]' "$2" | sed "s|$ROOT/||" | head -20
  fi
}

# --- What changed ---------------------------------------------------------------------------------
CHANGED="$( { git diff --name-only HEAD; git ls-files --others --exclude-standard; } | sort -u)"
changed() { [[ "$FULL" == true ]] || grep -qE "$1" <<<"$CHANGED"; }

if [[ "$FULL" == false && "$LIVE" == false && -z "$CHANGED" ]]; then
  echo "No changes since HEAD; nothing to verify. (Use --full to run everything.)"
  exit 0
fi

# --- Main app (Java) ------------------------------------------------------------------------------
app_java='^(src/.*\.(java|proto)|pom\.xml|\.mvn/|api-specs/)'
app_yaml='^src/main/resources/application.*\.ya?ml$'

if [[ -z "$MVN" ]]; then
  changed "$app_java|$app_yaml|^client/" && skip "Maven checks" "mvn not found"
elif [[ "$FULL" == true ]]; then
  run_check "App: format, compile, all tests (mvn clean verify)" app-verify \
    "$MVN" -B clean verify
  check_error_prone "App: zero Error Prone warnings" "$LOG_DIR/app-verify.log"
elif changed "$app_java|$app_yaml"; then
  run_check "App: formatting (spotless:check)" app-spotless "$MVN" -B -q spotless:check

  # Pick tests: <Class>Test / <Class>IntegrationTest, tests that mention the class, changed tests,
  # and extra ones from scripts/verify-test-map.txt.
  TESTS=""
  add_test() { [[ -n "$1" && " $TESTS " != *" $1 "* ]] && TESTS="$TESTS $1"; }
  RUN_ALL=false
  NO_TEST=""
  grep -qE '^(pom\.xml|\.mvn/|api-specs/)' <<<"$CHANGED" && RUN_ALL=true
  grep -qE '^src/main/proto/' <<<"$CHANGED" && { add_test EventManagerApiGrpcTest; add_test PaymentServiceClientTest; }
  grep -qE "$app_yaml" <<<"$CHANGED" && { add_test ApplicationYamlStructureTest; add_test EventManagerApplicationTests; }
  while IFS= read -r file; do
    [[ -z "$file" ]] && continue
    cls="$(basename "$file" .java)"
    case "$file" in
      src/test/java/*Test.java|src/test/java/*Tests.java) add_test "$cls" ;;
      src/test/java/*) RUN_ALL=true ;; # a shared test helper changed
      src/main/java/*.java)
        before="$TESTS"
        for t in $(find src/test/java \( -name "${cls}Test.java" -o -name "${cls}IntegrationTest.java" \) -exec basename {} .java \;) \
                 $(grep -rlw --include='*Test.java' --include='*Tests.java' "$cls" src/test/java | xargs -n1 basename 2>/dev/null | sed 's/\.java$//'); do
          add_test "$t"
        done
        while IFS=: read -r pattern tests; do
          [[ -z "$pattern" || "$pattern" == \#* ]] && continue
          # shellcheck disable=SC2254 # pattern is a deliberate glob
          case "$cls" in $pattern) for t in $tests; do add_test "$t"; done ;; esac
        done < scripts/verify-test-map.txt
        [[ "$TESTS" == "$before" ]] && NO_TEST="$NO_TEST $cls"
        ;;
    esac
  done < <(grep -E '^src/.*\.java$' <<<"$CHANGED")
  [[ -n "$TESTS" ]] && add_test ArchitectureTest
  set -- $TESTS
  [[ $# -gt 15 ]] && RUN_ALL=true

  if [[ "$RUN_ALL" == true ]]; then
    run_check "App: compile + all tests" app-test "$MVN" -B test
  elif [[ -n "$TESTS" ]]; then
    run_check "App: compile + $# test class(es):$TESTS" app-test \
      "$MVN" -B test -Dtest="$(echo $TESTS | tr ' ' ',')" -Dsurefire.failIfNoSpecifiedTests=false
  else
    run_check "App: compile" app-test "$MVN" -B test-compile
  fi
  check_error_prone "App: zero Error Prone warnings" "$LOG_DIR/app-test.log"
  if [[ -n "$NO_TEST" ]]; then
    echo "note: no test covers changed class(es):$NO_TEST. Add one, or a line in scripts/verify-test-map.txt."
  fi
fi

# --- Standalone client/ build ---------------------------------------------------------------------
if [[ -n "$MVN" ]] && changed '^client/'; then
  run_check "Client: format, compile, tests" client-verify \
    "$MVN" -B -f client/pom.xml $([[ "$FULL" == true ]] && echo clean) verify
  check_error_prone "Client: zero Error Prone warnings" "$LOG_DIR/client-verify.log"
fi

# --- React frontend -------------------------------------------------------------------------------
if changed '^frontend/'; then
  if ! command -v npm >/dev/null; then
    skip "Frontend" "npm not found"
  elif [[ ! -d frontend/node_modules ]]; then
    skip "Frontend" "run 'npm ci' in frontend/ first"
  else
    run_check "Frontend: lint (oxlint)" frontend-lint npm --prefix frontend run lint
    run_check "Frontend: type check + build" frontend-build npm --prefix frontend run build
  fi
fi

# --- Docker / compose -----------------------------------------------------------------------------
docker_ok() { command -v docker >/dev/null && docker info >/dev/null 2>&1; }
if changed '^(docker-compose\.yml|Dockerfile|monitoring/|\.env)'; then
  if docker_ok; then
    run_check "Docker: compose file is valid" compose-config docker compose config -q
  else
    skip "Docker: compose file" "docker not running"
  fi
fi
# The image builds with its own Maven inside Docker, so files it doesn't COPY (e.g. .mvn/) break it
# even when the local build passes. Builds the image only; the running container is untouched.
if changed '^(Dockerfile|\.dockerignore|pom\.xml|\.mvn/|api-specs/)'; then
  if docker_ok; then
    run_check "Docker: app image builds" docker-build docker compose build app
  else
    skip "Docker: app image build" "docker not running"
  fi
fi

# --- k6 load-test scripts (parse and evaluate options; no traffic) --------------------------------
if changed '^loadtest/k6/'; then
  if docker_ok; then
    for script in loadtest/k6/*.js; do
      run_check "k6: $(basename "$script") parses" "k6-$(basename "$script" .js)" \
        docker run --rm -v "$ROOT/loadtest/k6:/scripts" "${K6_IMAGE:-grafana/k6:1.0.0}" \
        inspect "/scripts/$(basename "$script")"
    done
  else
    skip "k6 scripts" "docker not running"
  fi
fi

# --- Live: rebuild the app container, wait for health, k6 smoke ----------------------------------
if [[ "$LIVE" == true ]]; then
  if ! docker_ok; then
    skip "Live checks" "docker not running"
  elif run_check "Live: rebuild and start app container" live-up docker compose up -d --build app; then
    printf '… Live: waiting for /actuator/health\n'
    healthy=false
    for _ in $(seq 1 60); do
      if curl -fsS http://localhost:8080/actuator/health 2>/dev/null | grep -q '"UP"'; then healthy=true; break; fi
      sleep 3
    done
    if [[ "$healthy" == true ]]; then
      record PASS "Live: app reports UP"
      run_check "Live: k6 smoke (browse.js)" live-k6 loadtest/k6/run.sh browse.js
    else
      record FAIL "Live: app reports UP" "not healthy after 3 min; see docker logs eventmanager-app"
    fi
  fi
fi

# --- Summary --------------------------------------------------------------------------------------
echo
echo "== verify summary =="
if [[ -z "$RESULTS" ]]; then
  echo "No checks apply to the changed files (docs or other non-code files only)."
else
  printf '%s' "$RESULTS"
fi
if [[ $FAILED -gt 0 ]]; then
  echo "$FAILED check(s) failed."
  exit 1
fi
echo "All checks passed."
