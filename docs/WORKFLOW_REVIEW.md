# Independent reviews

Give each reviewer a self-contained brief. Include the task file path and, for implementation reviews, the full
commit range (`<base>..HEAD`) and affected modules. Include any uncommitted changes in scope explicitly.
`docs/tasks/` is ignored by Git. If the reviewer cannot access the task file, include its goal, acceptance criteria,
scope and agreed verification in the brief.

Reviewers work read-only. Use a fresh review context with the brief and repository evidence, independent of the
implementing conversation. The main session verifies findings and makes any fixes.

Use independent read-only subagents in Codex. In Claude Code, use the profiles and review commands in
[Claude Code compatibility](../CLAUDE.md). The same review steps apply in
[both working modes](WORKFLOW_GIT.md#working-modes). In manual mode, give reviewers the base commit and the full
uncommitted diff in scope whenever the user has not yet committed the changes.

## Builder check before «го»

Read the brief, the root and relevant module `AGENTS.md` files, the module decision logs, and any implementation
needed to resolve questions the plan leaves open.

Report only unresolved questions whose answers would change behavior, contracts, data, security or verification.
Rank them by importance and say why each answer matters. Resolve questions the repository already answers and
leave ordinary implementation choices to the builder.

## Correctness review

Read the full diff and the relevant code and tests. Look for defects, regressions, and missed error paths. For
auth/security changes, also review the affected authorization, data exposure and secret-handling boundaries.
Report actionable findings with their locations and concrete failure scenarios.

## Review against the task

Read the task and the applicable `AGENTS.md` files, then check the full diff in this order:

1. Match each criterion to its implementation. Flag missing behavior or behavior outside the agreed scope.
2. Verify that criteria, edge cases and errors have tests at the layer required by the repository. Look for
   hollow assertions, mocks of the class under test and unsupported changes to expectations.
3. Check project rules that require judgment, including secret masking, service boundaries, `find*`/`get*`
   contracts and architecture decisions that belong in a decision log.

List material findings in order of severity. Include a file and line, the applicable criterion or rule, and a
concrete failure scenario. End with the criteria you verified.

## After review

Recheck the full range if fixes add commits. Resolve confirmed findings before expensive Docker-based checks.
Record the reviewed range, findings, resolutions and any unavailable checks in the task file.
