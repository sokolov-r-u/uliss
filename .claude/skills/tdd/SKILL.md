---
name: tdd
description: Use when implementing or fixing behavior in a JVM module (auth, user, note, lib/*) — before writing production code. Red-Green-Refactor for this repo, enforced by .claude/hooks/tdd-gate.sh.
---

Read `.agents/skills/tdd/SKILL.md` from the repository root and follow its shared procedure.

Claude Code's `.claude/hooks/tdd-gate.sh` blocks JVM production edits until a test was edited and a Gradle test
or test-compilation task failed for that module in this session. Reach the expected red result before implementing.
The content guard also blocks prohibited test edits. Follow the hook's denial.

For an approved TDD exception, only the user disables the gate by creating `.claude/tdd-state/off`. They
re-enable it by removing that file.
