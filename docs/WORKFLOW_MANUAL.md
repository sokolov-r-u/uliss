# Manual mode

Manual mode is a stricter, step-by-step workflow. It is off by default.

- Enter: the user says "ручной режим". Exit: the user says "обычный режим". It lasts until exited or until the session
  ends; a new session always starts in the default mode. An explicit manual request takes precedence for labelled
  issues too. Exiting restores the [default workflow](WORKFLOW_GIT.md#working-modes).
- Every rule of the default workflow in the root [AGENTS.md](../AGENTS.md) still applies unless this file overrides it.

## Overrides

- The user makes all commits, pushes and PRs. Read-only Git, staging explicit paths and safe branch switches are
  allowed. The agent also avoids history changes, tags and merges, including merges through `git pull`.
  See [Git workflow](WORKFLOW_GIT.md) for branch rules and client enforcement.
- Change at most 5 unique version-controlled files in one autonomous batch. New files count; repeated edits to the same
  file do not. Documentation (`*.md`), the ignored task journal, and generated build/cache files do not count.
- If another batch is needed, stop after changing and checking the fifth file. Provide the diff and verification
  summary for user review. Start a new count after approval. A final batch of up to 5 files needs no separate
  file-count checkpoint.
- Changes the user asks for while reviewing a batch are not limited by file count.
- Stop after each logical code step (code, its tests, test run, task-file update) and wait for an explicit go-ahead,
  even when the whole plan was approved beforehand and regardless of the permission mode.
- Anything that executes project behavior beyond tests and read-only build/compile tasks requires per-request
  permission.
