# Repository instructions

## Before editing

- For code changes, inspect the relevant implementation and tests before proposing or editing code.
- For every touched module, explicitly open its closest `AGENTS.md` and `README.md` before editing, including
  when the session starts at the repository root.
- For a documentation-only task, read the relevant Markdown and stay within the requested source scope.
- For a design-system component, also read its adjacent `<Component>.prompt.md` before using or changing it.
- Treat source code, migrations, manifests, the Gradle wrapper, and the version catalog as authoritative. Documentation
  and ignored task files can be stale.

## Working modes

- The default mode is described below. Switch to [manual mode](docs/WORKFLOW_MANUAL.md) only when the user says
  "ручной режим", and back on "обычный режим". See [Git workflow](docs/WORKFLOW_GIT.md) for the mode comparison,
  publishing confirmations and client enforcement during the transition.
- The [agent-ready workflow](docs/WORKFLOW_GIT.md#agent-ready-workflow) is the default for an eligible backlog issue
  explicitly started by the maintainer in a new Codex chat. Manual mode takes precedence.

## Task lifecycle

1. **Discussion.** Before any code, ask until the final result and acceptance criteria are unambiguous: behavior,
   edge cases, errors, UI, what is out of scope. Ask in Russian; use the web when it helps. Do not write code yet.
   Use `discuss` to compare architecture options, agree on material choices and write observable acceptance
   criteria in EARS form (always, when, while, or if). Run the builder check when material questions remain
   in the plan. In the agent-ready workflow, use the existing issue and ask only about material gaps.
2. **Plan.** Write `docs/tasks/YYYY-MM-DD-<short-name>.md` from `docs/TASK_TEMPLATE.md`, in Russian. Split the work
   into logical blocks; each block is one commit and lists its tests. Skip the file only when the user explicitly says
   to just do a small change.
3. **Split large work.** If the result needs a lot of code and contains several separately testable features, propose
   an epic: `docs/tasks/YYYY-MM-DD-<name>-epic.md` linking child tasks. Start with a simple working version, then add
   complexity in later tasks (separate PRs). Every task must end with something the user can test, normally through
   the UI; backend-only results are tested together with the user via requests.
4. **Start.** Implement only after an explicit go-ahead. For an eligible agent-ready issue, the maintainer's explicit
   start counts as the go-ahead once material questions are resolved. The label alone is insufficient.
5. **Implement.** Follow the plan block by block with TDD and commit each block (see Commits). Do not stop between
   blocks. Stop and ask only when the plan or a contract must change, a failure is unrelated or repeats without
   progress, a contract would have to be weakened, or the scope grows materially.
6. **Finish.** Run the code review (see Subagents) and fix confirmed findings before the slow Docker-based checks
   (`integrationTest`, the task's own Playwright specs), so a finding never forces another long run; then run the final
   verification, write the report into the task file, and give the user a short version of it in the final message
   (see Final report). The full Playwright/visual suite runs only in CI on the pull request; watch its `visual-checks`
   job there (`module/web/AGENTS.md`). A task that changes behavior is done after the user reports the manual test
   result. For documentation-only changes, verify the affected instructions and references.

- Do not resume an existing task file merely because its name looks related. First verify its status, base commit, and
  claims against the current branch and code.
- Keep the task file current after each block. Record durable deferred work in `docs/TECH_DEBT.md`, not in source
  TODO/FIXME comments.

## Architecture decisions

- Every decision that matters for the architecture or for understanding the project — agreed in discussion or taken
  by the agent during autonomous work — is appended to the end of the owning module's `DECISIONS.md`. Decisions that span
  several modules go to `docs/DECISIONS.md`. Create the module file on its first decision.
- Append only. A changed or reversed decision gets a new entry that names the one it replaces; old entries stay.
- Entry: `## YYYY-MM-DD — <title>`, then **Context** (when not obvious), **Decision**, **Consequences** (when any), and
  **Source** (commits and/or the task file). English, concise.
- Commit the entry with the code that implements the decision. Skip routine choices that the code already makes
  obvious.

## Commits

- Never commit to `main`. If the current branch is `main` or an already merged task branch, create the task branch
  yourself from `origin/main` (`git switch -c <name> --no-track origin/main`) and say which one you created.
- A branch you create uses `<PREFIX>-<short-kebab-name>` (e.g. `FE-constellations-tree`), prefixed with `codex/`
  when working in Codex.
  If the user already chose a task branch, keep its name.
- For other work, use the main checkout. Use `git switch` for branch changes
  and stop if it would overwrite local edits. Keep unrelated work out of commits and tell the user which branch is active.
  The agent-ready workflow uses an isolated checkout of its task branch.
- Work on the current branch. One commit per logical block, containing its changes and any relevant tests.
  Run the checks applicable to that block before committing.
- Stage explicit paths, never `git add -A`. Task files are gitignored and never committed.
- Message: `<PREFIX>  - <short imperative summary>` in English, where the prefix is the task type: `DE` defect,
  `FE` feature, `TD` tech debt. Use the actual author information for any requested co-author trailer.
- For other approved work in ordinary mode, ask for confirmation to push the task branch. After the push, obtain a separate confirmation
  before opening a PR (`gh pr create`). Use the available approval mechanism or ask the user directly. Never push
  `main` or force-push.
- For the agent-ready workflow, the explicit start supplies project approval for both publishing steps. Platform
  permission prompts still apply.
- Never amend, revert, reset, rebase, tag, merge a PR, or force anything without explicit per-request permission.
  `git pull` and `git merge` are allowed on a task branch (no `--rebase`); on `main` only with `--ff-only`.

## Testing rules

- Red–Green–Refactor: write the test first, run it and see it fail for the expected reason (record the reason in the
  task file), implement until green, then refactor with the tests still green.
- TDD and test-first apply only to behavior in `module/**/src/main`. Config files, examples, documentation, and answers
  to the user's questions are just changed, with no tests; a library claim is checked from its docs or source, not with
  a test added to the repository.
- A bug fix starts with a regression test that reproduces the bug.
- Exception — `module/web` (its tests are slow): implement, run `typecheck`, then obtain permission to deploy for the
  user's UI check. Write and run the Vitest/Playwright tests after the user confirms the result in the UI
  (see `module/web/AGENTS.md`).
  The agent-ready workflow replaces the pre-test UI confirmation and deployment sequence in `module/web/AGENTS.md`.
  Run typecheck, complete the applicable web regression tests, and pass required CI before handing off the isolated
  local PR revision for manual verification. The existing test layers still apply.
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
  their wording, wiring, pure moves) gets no filler test: say so and ask the user to allow it without TDD (see the `tdd` skill). A log line's real contract, such as never containing secrets, is tested.
- Tests are deterministic: inject `Clock`, no `Thread.sleep` (use Awaitility), no dependence on execution order.
- Forbidden: `@Disabled`/`skip`/`only`, weakening assertions, deleting tests to make the build pass, mocking the class
  under test. Test expectations may change only when the requested behavior intentionally changes the contract; explain
  it in the report.
- One exception: inside an epic, a Playwright/visual test of a screen that a later task of the same epic changes again
  may be skipped with an epic marker and re-enabled in the epic's final task (see `module/web/AGENTS.md`). Vitest and
  JVM tests are never skipped.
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

## Subagents and skills

- Set up the shared skills using the [local setup instructions](README.md#shared-agent-skills).
  Use `discuss` for a new task requiring a plan, `tdd` for JVM behavior changes, and `debugging` to
  investigate a failure before a fix. Project instructions govern test order and approvals.
- During debugging, check [Troubleshooting](docs/TROUBLESHOOTING.md) for known environmental failures and add
  confirmed recurring causes. After three unsuccessful fixes, discuss the evidence and options before trying again.
- Use independent, read-only subagents for the builder check and the two final reviews described in
  [Review workflow](docs/WORKFLOW_REVIEW.md). Give each a self-contained brief. Subagents can also handle broad
  read-only searches and self-contained web research. Keep implementation and TDD in the main session.
- Verify every review finding against the relevant evidence, discuss findings in Russian, and fix confirmed issues.
  When a required independent review is unavailable, record it as unverified in the final report.
- Before claiming that a check passes, run it in the same turn and report the command and its result.

## Final report

Written into the task file; the final message gives the user a short version:

- what was done and the list of commits;
- tests by layer and what they cover, coverage numbers, code-review findings and how they were resolved;
- what was not verified and known risks;
- a manual test checklist: what to start, UI steps, expected result, edge cases worth trying.

## Hard operational limits

The explicit agent-ready start supplies per-issue permission to push the task branch and run the exact PR
revision in isolated local Docker, including normal application startup and migrations against its isolated
test database. All other operational limits and platform permission checks still apply.

Obtain explicit per-request permission before crossing the following limits:

- Do not run applications: no `bootRun`, service/jar launch, dev server, preview server, or full-stack startup.
- Do not stop processes with `kill`, `pkill`, PID/port termination, or equivalents.
- Do not execute database scripts, migrations, DDL/DML, `psql`, or database writes. Database inspection is read-only and
  only when explicitly requested.
- Use the publishing approval for the selected workflow (see Commits). Never push `main` or rewrite history.
- Do not publish the design-system mirror (`/design-sync`) unless the request asks for a sync.
- Tests and read-only build/compile tasks may run without additional permission. Anything else that executes project
  behavior requires permission.
- During the transition, the existing automatic guards run in Claude Code. In Codex, follow these limits, use its
  permission prompts where applicable, and only claim automatic enforcement for guards verified in that environment.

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
  `docs/ROADMAP.md`; domain decisions (constellations, sky, updates) live in `docs/DOMAIN.md`.
