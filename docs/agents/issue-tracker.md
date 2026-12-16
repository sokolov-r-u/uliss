# Issue tracker

Use the `gh` CLI to read, create, and update issues in `sokolov-r-u/uliss`.
Publish specifications and implementation tickets as GitHub issues.

Verify the target with `gh repo view --json nameWithOwner` before publishing.
Use `gh issue view` and `gh issue list` to read issues, `gh issue create`
to publish them, and `gh issue comment` and `gh issue edit` to update them.

Use GitHub sub-issues to link implementation tickets to their parent and
native issue dependencies to record blockers. An open blocker keeps a
ticket from starting.

**PRs as a request surface: no.**

Follow the [Uliss agent-ready workflow](../WORKFLOW_GIT.md#agent-ready-workflow)
when starting implementation. The maintainer applies `agent-ready` and
explicitly starts one issue in a new Codex chat.
