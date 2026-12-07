# Git workflow

[AGENTS.md](../AGENTS.md#commits) defines the shared repository rules. Outside the pilot, both clients use the main
checkout and `git switch` for branch changes. Keep the branch the user or session already chose. When starting from `main`
or a merged task branch, create a task branch from the current `origin/main` with
`git switch -c <name> --no-track origin/main`. Use `<DE|FE|TD>-<short-kebab-name>`, with the `codex/` prefix in
Codex. Keep an existing Claude Code session branch named `claude/<name>-<hash>`. Stop if switching would
overwrite local edits. Stage explicit paths and keep unrelated edits and ignored task files out of commits.

## Working modes

| | Default | Manual (`ручной режим`) |
|---|---|---|
| Local commits | One commit per logical block after its checks. Use `<DE\|FE\|TD>  - <imperative summary>`. | The user commits. The agent may stage explicit paths. |
| Checkpoints | Continue through approved blocks. | Follow the [five-file limit and code-step approval](WORKFLOW_MANUAL.md#overrides). |
| Reviews | Independent builder check where applicable, then independent correctness and task reviews. | The same reviews can use a base commit plus the in-scope diff. |
| Push and PR | Confirm each separately in the order below. | The user pushes and opens PRs. |

Use the [review briefs](WORKFLOW_REVIEW.md) and resolve confirmed findings before slow verification. Review and
verification results belong in the task file when the task has one. Back in `обычный режим`, the default rules
apply again.

## Publishing a task branch

For tasks outside the pilot, use these approval steps:

1. Report the checked branch and local commits, then request permission to push the named task branch.
2. Verify the push. If opening a PR is requested, ask separately, naming the head and base branches. Open it
   only after that confirmation. For an existing PR, a verified push updates its head.

Keep the two operations separate across clients and tools, including when a client already grants access to the
command or connector. Never push `main` or force-push.

## Agent-ready pilot

The pilot in [#128](https://github.com/sokolov-r-u/uliss/issues/128) covers one small issue after these rules are
accepted. The pilot issue must leave AI behavior unchanged. Use one run, with at most one issue in progress.
Do not start background runs or automatic reruns.

1. Discuss the task with the maintainer before filing it. Write the issue in English and include expected behavior,
   out-of-scope changes, and acceptance checks. Suggestions can stay in the backlog until the maintainer starts one.
2. The maintainer applies `agent-ready` and explicitly starts the issue in a new Codex chat. Codex verifies the
   label, applies `In Progress`, and reads the issue. Ask only about gaps that affect the outcome. The label marks
   eligibility and never starts work. Use separate labels for eligibility and progress.
3. Fetch `origin/main` and create an isolated checkout of a task branch from that revision. Keep the maintainer's
   checkout and unrelated work intact. Implement within scope, add applicable regression tests, and run relevant
   checks. Complete UI regression tests before the manual handoff. Run the independent correctness and task
   reviews, adding a defensive security review for changes to authorization, user data handling, or trust
   boundaries. Fix confirmed findings before publishing.
4. Commit, push only the task branch, and open a PR against `main`. Fix required CI failures caused by the change
   without weakening checks. Run the exact PR head locally in Docker and verify that it starts and is reachable.
   Use separate image references, ports, volumes, and test-only settings and credentials so startup cannot affect
   the working deployment or access production data. If a fix changes the PR head, refresh the local version.
5. Once required checks pass and the matching local version is ready, replace `In Progress` with `In Review`.
   Give the maintainer the PR link, local entry point, short manual test script, and check results. If a required
   check or local launch is blocked, report the blocker and keep `In Progress`. The maintainer manually verifies
   every PR and decides whether to merge.

For the pilot issue only, the explicit start authorizes status updates, isolated branching, implementation, tests,
reviews, commits, task-branch push, PR creation, and isolated local Docker startup. It takes precedence if manual
mode was enabled in the pilot chat. The previous mode resumes when pilot work ends. Use normal platform permission
prompts and record any that the pilot required. Do not broaden repository or machine access.
Required approval of a change to visual baselines still applies. The explicit start covers pushing approved
in-scope changes, including CI fixes.

Pause for the maintainer before changing an architectural decision or pattern, an agreed behavior or contract,
scope, or how Uliss interacts with AI. Applying an established pattern as-is is routine. Codex never merges,
pushes to `main`, force-pushes, deploys outside the isolated local Docker environment, or accesses production data.

## Client enforcement during the transition

| Where | Active controls |
|---|---|
| Claude Code | [Project permissions](../.claude/settings.json) and [tool hooks](../.claude/hooks/) prompt for push and PR creation when submitted as separate tool calls. The shell hook blocks recognized commands that commit or push to `main`, force-push, rewrite history or stage files in bulk. It checks the commit message, blocks direct commands such as `kill`, `pkill` and `psql`, and gates common application lifecycle commands. Shell and file hooks cover environment-file access. Edit hooks cover forbidden source/test additions and JVM test-first evidence. The working mode and completion of independent reviews remain session rules. |
| Codex | The session's filesystem, network and tool permission controls apply. The [project hook](../.codex/hooks.json), once trusted in the client, blocks the live `promptEval` Gradle task in shell tool calls. Follow `AGENTS.md` and the selected mode in every tool. Outside the agent-ready pilot, request the two publishing confirmations even if tool access is already available. |
| GitHub Actions | [PR checks](../.github/workflows/pr-checks.yml) run build, test and visual checks on PR events. These jobs run after branch publication and PR creation. |

The [Codex guard follow-up](TECH_DEBT.md#codex-workflow-guards) records the remaining automation work.
