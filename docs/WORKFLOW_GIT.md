# Git workflow

[AGENTS.md](../AGENTS.md#commits) defines the shared repository rules. Both clients use the main checkout and
`git switch` for branch changes. Keep the branch the user or session already chose. When starting from `main`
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

1. Report the checked branch and local commits, then request permission to push the named task branch.
2. Verify the push. If opening a PR is requested, ask separately, naming the head and base branches. Open it
   only after that confirmation. For an existing PR, a verified push updates its head.

Keep the two operations separate across clients and tools, including when a client already grants access to the
command or connector. Never push `main` or force-push.

## Client enforcement during the transition

| Where | Active controls |
|---|---|
| Claude Code | [Project permissions](../.claude/settings.json) and [tool hooks](../.claude/hooks/) prompt for push and PR creation when submitted as separate tool calls. The shell hook blocks recognized commands that commit or push to `main`, force-push, rewrite history or stage files in bulk. It checks the commit message, blocks direct commands such as `kill`, `pkill` and `psql`, and gates common application lifecycle commands. Shell and file hooks cover environment-file access. Edit hooks cover forbidden source/test additions and JVM test-first evidence. The working mode and completion of independent reviews remain session rules. |
| Codex | The session's filesystem, network and tool permission controls apply. The [project hook](../.codex/hooks.json), once trusted in the client, blocks the live `promptEval` Gradle task in shell tool calls. Follow `AGENTS.md` and the selected mode in every tool. Request the two publishing confirmations even if tool access is already available. |
| GitHub Actions | [PR checks](../.github/workflows/pr-checks.yml) run build, test and visual checks on PR events. These jobs run after branch publication and PR creation. |

The [Codex guard follow-up](TECH_DEBT.md#codex-workflow-guards) records the remaining automation work.
