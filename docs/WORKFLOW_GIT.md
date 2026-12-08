# Git workflow

[AGENTS.md](../AGENTS.md#commits) defines the shared repository rules. Outside the agent-ready workflow, both clients use the main
checkout and `git switch` for branch changes. Keep the branch the user or session already chose. When starting from `main`
or a merged task branch, create a task branch from the current `origin/main` with
`git switch -c <name> --no-track origin/main`. Use `<DE|FE|TD>-<short-kebab-name>`, with the `codex/` prefix in
Codex. Keep an existing Claude Code session branch named `claude/<name>-<hash>`. Stop if switching would
overwrite local edits. Stage explicit paths and keep unrelated edits and ignored task files out of commits.

## Working modes

| | Default for eligible Codex issues | Other approved work | Manual (`ручной режим`) |
|---|---|---|---|
| Local commits | Agent commits checked blocks. | Agent commits checked blocks. | The user commits. The agent may stage explicit paths. |
| Checkpoints | Continue within the approved issue scope. | Continue through approved blocks. | Follow the [five-file limit and code-step approval](WORKFLOW_MANUAL.md#overrides). |
| Reviews | Independent builder check where applicable, then independent correctness and task reviews. | The same review steps apply. | The same reviews can use a base commit plus the in-scope diff. |
| Push and PR | Explicit start supplies project approval for both. | Confirm each separately in the order below. | The user pushes and opens PRs. |

Use the [review briefs](WORKFLOW_REVIEW.md) and resolve confirmed findings before slow verification. Review and
verification results belong in the task file when the task has one. Back in `обычный режим`, the default rules
apply again.

## Publishing a task branch

For other approved work in ordinary mode, use these approval steps. In manual mode the maintainer publishes.

1. Report the checked branch and local commits, then request permission to push the named task branch.
2. Verify the push. If opening a PR is requested, ask separately, naming the head and base branches. Open it
   only after that confirmation. For an existing PR, a verified push updates its head.

Keep the two operations separate across clients and tools, including when a client already grants access to the
command or connector. Never push `main` or force-push.

## Agent-ready workflow

This is the default in Codex for eligible backlog issues. [#128](https://github.com/sokolov-r-u/uliss/issues/128)
records the original pilot.

- The maintainer applies `agent-ready` and explicitly requests work on one specific issue in a new Codex chat.
  Read the issue and verify the label. Work on one issue at a time.
- The label alone leaves an issue in the backlog. Agents may suggest tasks. The maintainer starts them. Background
  runs and automatic reruns are prohibited.
- If the label is absent, leave it to the maintainer. An explicit request for ordinary work follows the normal
  discussion and approval steps.
- An explicit request for [manual mode](WORKFLOW_MANUAL.md) takes precedence even on a labelled issue.
  `обычный режим` restores the default rules.

Use the issue and repository to resolve routine details. An explicit start is the go-ahead once material questions
are resolved. An existing issue can supply the agreed scope and acceptance criteria. Pause and ask in Russian
before changing architecture, introducing a pattern, changing the agreed scope or contract, or changing how Uliss
interacts with AI. Reusing an established pattern needs no extra approval.

1. Fetch current `origin/main` and create an isolated checkout of a task branch from that revision. Keep the
   maintainer's checkout and unrelated work intact. Add `In Progress` to the issue and retain `agent-ready`.
2. Implement within scope and run the applicable checks and regression tests. Complete UI regression tests before
   the manual handoff. Run independent correctness and task reviews, adding a defensive security review for changes
   to authorization, user data handling, or trust boundaries. Resolve confirmed findings before publishing.
3. Push only the checked task branch and open a PR to `main`. Fix required CI failures caused by the change while
   preserving the checks. Run the exact PR head locally in Docker and verify that it starts and is reachable.
   Use separate image references, ports, volumes, and test-only settings and credentials. Refresh the local version
   if a fix changes the PR head.
4. Once required checks pass and the matching local version is ready, replace `In Progress` with `In Review`.
   Give the maintainer the PR link, local entry point, short manual test script, and check results. If a required
   check or local launch is blocked, report the blocker and keep `In Progress`. The maintainer reviews every PR
   manually and alone decides whether to merge.

The explicit start supplies project approval for status updates, implementation, checks, reviews, commits,
task-branch push, PR creation, and isolated local Docker startup for this issue. Platform permission checks and
approval of visual baseline changes still apply. The approval covers in-scope CI fixes. Codex never merges,
pushes to `main`, force-pushes, deploys outside the isolated local Docker environment, or accesses production data.

## Client enforcement during the transition

| Where | Active controls |
|---|---|
| Claude Code | [Project permissions](../.claude/settings.json) and [tool hooks](../.claude/hooks/) prompt for push and PR creation when submitted as separate tool calls. The shell hook blocks recognized commands that commit or push to `main`, force-push, rewrite history or stage files in bulk. It checks the commit message, blocks direct commands such as `kill`, `pkill` and `psql`, and gates common application lifecycle commands. Shell and file hooks cover environment-file access. Edit hooks cover forbidden source/test additions and JVM test-first evidence. The working mode and completion of independent reviews remain session rules. |
| Codex | The session's filesystem, network and tool permission controls apply. The [project hook](../.codex/hooks.json), once trusted in the client, blocks the live `promptEval` Gradle task in shell tool calls. Follow `AGENTS.md` and the selected mode in every tool. For other approved work in ordinary mode, request the two publishing confirmations even if tool access is already available. |
| GitHub Actions | [PR checks](../.github/workflows/pr-checks.yml) run build, test and visual checks on PR events. These jobs run after branch publication and PR creation. |

The [Codex guard follow-up](TECH_DEBT.md#codex-workflow-guards) records the remaining automation work.
