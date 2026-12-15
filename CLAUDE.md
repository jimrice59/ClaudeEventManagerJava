# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Project instructions used to live entirely in this file. They've been split into `.claude/rules/` so
that only genuinely global context (build/run commands, the request-flow/API map) loads into every
session, while everything else (per-feature docs like rate limiting, Cassandra dual-write, the
Thymeleaf UI, Kafka, etc.) loads only when Claude is actually reading files in that part of the
codebase. See `.claude/rules/*.md` — each file's frontmatter (`paths:`, if present) shows what it's
scoped to; files with no frontmatter are global.

## Working agreements

- **Commit and push after every logical change**, directly to `main`: one logical change per
  commit, with a short sentence-case message in the imperative and no `feat:`-style prefix (match
  `git log`). Nothing commits automatically, so don't end a task with uncommitted work.
- **Keep docs in sync in the same commit.** When a change affects what they describe, update
  `.claude/rules/architecture-overview.md`, `docs/design-document.md`, and the scoped rule
  covering the changed code. Also update the OpenAPI `@Operation` text and Javadoc on the changed
  endpoints and methods. Notable changes also get an entry in `docs/recent-changes.md` (under the
  current month, newest month at the top); it keeps only the last three months, so delete older months when adding one.
- **Verify before committing:** after any change that could introduce a bug, run the `verify`
  skill (`scripts/verify.sh`; `--full` for security, transactions, ticket state, payment or
  `pom.xml` changes). Fix every failure before committing; never weaken a test to pass. The
  `.githooks/pre-commit` hook runs the same script (enable per clone with
  `git config core.hooksPath .githooks`).

## Where conventions live

- Java code style: `.claude/rules/java-conventions.md` (project-specific); generic Java defaults
  are in the user-level `~/.claude/rules/java-conventions.md`, which isn't in the repo
- Dependency injection, logging, exceptions, transactions: `dependency-injection.md`, `logging.md`,
  `exception-handling.md`, `io-and-transactions.md` (all in `.claude/rules/`)
- Tests: `test-conventions.md`; React frontend: `frontend.md`
