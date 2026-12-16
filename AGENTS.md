# Repository instructions

## Before editing

- For code changes, inspect the relevant implementation and tests before proposing or editing code.
- For every touched module, explicitly open its closest `AGENTS.md` and `README.md` before editing, including
  when the session starts at the repository root.
- For a documentation-only task, read the relevant Markdown and stay within the requested source scope.
- For a design-system component, also read its adjacent `<Component>.prompt.md` before using or changing it.
- Treat source code, migrations, manifests, the Gradle wrapper, and the version catalog as authoritative. Documentation
  and ignored task files can be stale.

## Agent skills

Use the shared `agent-skills` collection. See the [issue tracker](docs/agents/issue-tracker.md),
[triage labels](docs/agents/triage-labels.md), and [domain documentation](docs/agents/domain.md).

GitHub issues hold the agreed scope and acceptance criteria for backlog work. A small change can use the scope agreed
in chat. Use an ignored `docs/tasks/` file when a working journal helps. An explicit implementation request authorizes
work and local commits within the agreed scope. Clarify material gaps before implementing.

## Architecture decisions

- Every decision that matters for the architecture or for understanding the project — agreed in discussion or taken
  by the agent during autonomous work — is appended to the end of the owning module's `DECISIONS.md`. Decisions that span
  several modules go to `docs/DECISIONS.md`. Create the module file on its first decision.
- Keep each log current. When a decision changes, consolidate the active rule and preserve any conditions and
  rationale that still apply. Remove fully superseded text from the active log. Link to a pinned Git revision where
  the earlier text helps explain the decision.
- See [domain documentation for engineering skills](docs/agents/domain.md) for the glossary, product rules and
  the decision logs used as ADRs.
- Entry: `## YYYY-MM-DD — <title>`, then **Context** (when not obvious), **Decision**, **Consequences** (when any), and
  **Source** (commits and/or the task file). English, concise.
- Commit the entry with the code that implements the decision. Skip routine choices that the code already makes
  obvious.

## Commits

- Check the current branch and worktree before editing. From `main` or a merged task branch, create a task branch from
  current `origin/main` with `git switch -c <name> --no-track origin/main`. Keep a task branch the user already chose.
  Stop if switching would overwrite local edits.
- Name new branches `<PREFIX>-<short-kebab-name>`, with the `codex/` prefix in Codex. Use `DE` for defects, `FE`
  for features, and `TD` for tech debt.
- Commit checked, logical changes. Stage explicit paths and keep unrelated edits and ignored task files out of commits.
  Use `<PREFIX>  - <short imperative summary>` in English and the actual author information for requested trailers.
- An explicit `pr` invocation or request to publish a PR authorizes pushing the checked task branch and opening or
  updating its PR. Verify the destination and the PR head, then check applicable GitHub Actions jobs on that head and
  report their results. For web changes, include `visual-checks`.
- Never commit or push to `main` or force-push. Obtain explicit per-request permission before amending, reverting,
  resetting, rebasing, tagging, or merging a PR. Pull and merge on task branches without rebasing. On `main`, pull
  only with `--ff-only`.

## Testing rules

- Red–Green–Refactor: write the test first, run it and see it fail for the expected reason, implement until green, then refactor with the tests still green.
- TDD and test-first apply only to behavior in `module/**/src/main`. Config files, examples, documentation, and answers
  to the user's questions are just changed, with no tests; a library claim is checked from its docs or source, not with
  a test added to the repository.
- A bug fix starts with a regression test that reproduces the bug.
- For web changes, complete applicable local typecheck, Vitest, and build checks before manual acceptance.
  Run Playwright tests and generate visual baselines only in GitHub Actions. See [web verification](module/web/AGENTS.md#testing-workflow).
- Required layers for changed behavior:
  - unit tests for domain and service logic, including error paths and edge cases;
  - integration tests (`integrationTest`, Testcontainers, real Postgres) for repositories and queries, transactions,
    controllers with validation and error mapping, security chains, gRPC, outbox and streaming;
  - web: Vitest for logic, hooks, and components with behavior; Playwright for changed user flows.
- Property-based tests (jqwik; add it to the version catalog on first use) for parsers, validators, mappers,
  serialization round trips, and invariants such as pagination, idempotency, ordering, and lease/fencing.
  Coverage-guided
  fuzzing (Jazzer) only for parsing untrusted external input, agreed in the plan.
- Tests must be useful: assert behavior and contracts, not that a value passes through unchanged. Do not test getters,
  setters, or `toString` without logic, plain DTOs, or plain config. Non-trivial `toString` (inheritance, masking) is
  tested.
- Before writing a test, name the regression it would catch. A change with no such behavior (diagnostic log lines and
  their wording, wiring, pure moves) gets no filler test. Test real contracts, such as keeping secrets out of logs.
- Tests are deterministic: inject `Clock`, no `Thread.sleep` (use Awaitility), no dependence on execution order.
- Forbidden: `@Disabled`/`skip`/`only`, weakening assertions, deleting tests to make the build pass, mocking the class
  under test. Test expectations may change only when the requested behavior intentionally changes the contract; explain
  it in the report.
- Report JaCoCo line and branch coverage of touched modules; aim for at least 80% on the service layer.
- Diagnose failures and fix issues within the agreed scope. IntelliJ diagnostics are a fast signal when available, never
  the final authority.
- During blocks run the narrowest relevant check. Final verification: `./gradlew build` plus `integrationTest` of every
  touched JVM module; for web changes `typecheck`, `test`, and `build`; for design-system changes its `typecheck` and `test`.
- Common commands:
  - `./gradlew :<module>:test`
  - `./gradlew :<module>:integrationTest` (requires Docker/Testcontainers)
  - `./gradlew build`
  - `npm run typecheck -w @uliss/web`
  - `npm run test -w @uliss/web`
  - `npm run build -w @uliss/web`
  - `npm run typecheck -w @uliss/design-system`
  - `npm run test -w @uliss/design-system`

## Review and verification

- Use the shared `code-review` for independent standards and specification reviews. Give reviewers the exact diff
  and agreed scope. Review authorization, data exposure, and secret handling when changing those boundaries.
- Verify and resolve confirmed findings before expensive checks such as `integrationTest`.
- Report the commits, checks and results, unresolved findings, and any manual acceptance still needed. Run each check
  before claiming it passed. For documentation changes, verify the affected instructions and links.

## Hard operational limits

- Obtain explicit per-request permission before starting or stopping an application or process, or running database
  scripts, migrations, or writes outside the test suite. Database inspection is read-only and requires an explicit request.
- Only the user runs live `:note:promptEval`. Keep it out of agent runs, builds, tests, and CI. The offline runner
  tests and saved-result tools are available.
- Publish the design-system mirror only when the user requests a sync.
- Tests and read-only builds or compilation may run without additional permission. Other operations that execute
  application behavior require permission.

## Engineering conventions

- Single responsibility per file: a service, controller, or other component file holds only that class. Annotations,
  exceptions, DTOs, configuration, and reusable helpers go to their own files in the package for their role
  (`annotation`, `exception`, `dto`, `config`, `utils`) — never declare them inside the file that happens to use them.
- Method naming: `find*` may return null/empty (absence is a valid outcome); `get*` is guaranteed non-null or throws
  — this applies even to methods returning a `List`.
- Kotlin/Spring: constructor injection only; controllers and repositories stay thin; business logic and transactional
  orchestration belong in services.
- Controllers do not call repositories directly. In the user module, keep Spring/JPA annotations out of
  domain/onboarding command types.
- A `data class` holding secrets (passwords, tokens, keys, client secrets, PKCE verifiers) overrides `toString` to
  omit them; the generated one prints every field into logs and exception messages.
- A secret passed as a parameter of a `@Service` or `@Repository` method (auth codes, OAuth state, tokens, passwords,
  keys) is annotated `@Sensitive` (`io.uliss.logging.annotation`), so `LoggingAspect` masks it in DEBUG call traces.
  Do not rely on the parameter name matching the aspect's fallback regex.
- Avoid Kotlin `!!`; if platform nullability makes it provably safe, add a short justification or remove the ambiguity.
- Versions live in `gradle/libs.versions.toml`; BOM-managed dependency versions are not duplicated in module builds.
- Package roots use `io.uliss.<module>`. Comments, code, logs, and commit messages are English-only and concise.
- Preserve current architecture decisions by default. Change them only when the user explicitly scopes the task to that
  decision.
- Each executable service owns its database schema. User and note REST controllers receive their service prefix through
  `uliss.web.path-prefix` (`WebMvcPathPrefixConfig` in `:security`); do not duplicate the prefix on individual controllers.

## Project map

- Applications: `module/auth`, `module/user/user-app` (`:user`), `module/note/note-app` (`:note`), and `module/web`.
- Shared JVM libraries: `database`, `exception`, `logging`, `monitoring`, `security`, and `validation` under
  `module/lib`; gRPC contracts are in `module/user/user-api`.
- The design system in `module/lib/uliss-design-system` is both npm package `@uliss/design-system` and Gradle module
  `:uliss-design-system`. `.design-sync/` holds its `/design-sync` inputs; the workflow is in that module's
  `AGENTS.md`.
- Known environmental and build failures live in [Troubleshooting](docs/TROUBLESHOOTING.md).
- Stable cross-cutting explanations live in `docs/ARCHITECTURE.md`; deployment commands and topology live in
  `docs/DEPLOYMENT.md`; agreed deferred work lives in `docs/TECH_DEBT.md`; decision logs live in each module's
  `DECISIONS.md` and in `docs/DECISIONS.md` (see Architecture decisions); product milestones live in
  `docs/planning/ROADMAP.md`; product rules live in [DOMAIN.md](docs/DOMAIN.md), and terminology lives in the [glossary](GLOSSARY.md).
