# Claude Code compatibility

@AGENTS.md

- Start sessions with `use_worktree: false`. Keep a session branch Claude Code already created (`claude/<name>-<hash>`).
- For a Claude-assisted commit, use the Claude co-author trailer with the actual model name and
  `<noreply@anthropic.com>`.
- Use the `.claude/skills/` entries and the `builder-check` and `reviewer` profiles in `.claude/agents/`.
  For the correctness review, use `/code-review` at medium effort, or high effort plus `/security-review` for
  auth/security changes.
- The permission rules in `.claude/settings.json` and the scripts in `.claude/hooks/` continue to enforce Git,
  process, environment-file, content and TDD restrictions. Follow a hook's denial. Its test entry point is
  `.claude/hooks/test/run.sh`. See [Git workflow](docs/WORKFLOW_GIT.md#client-enforcement-during-the-transition)
  for coverage and the Codex handoff. Superpowers remains disabled.

## Agent skills

### Issue tracker

Work is tracked in GitHub Issues for `sokolov-r-u/uliss`. See [issue-tracker.md](docs/agents/issue-tracker.md).

### Triage labels

Use the standard skill labels. See [triage-labels.md](docs/agents/triage-labels.md).

### Domain docs

Uliss uses a single-context glossary with project and module decision logs. See [domain.md](docs/agents/domain.md).
