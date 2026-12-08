# Web application instructions

Read the repository `AGENTS.md`, this module's `README.md`, and the relevant backend/design-system guidance before
editing the SPA.

## Invariants

- Browser calls use relative same-origin URLs. Do not expose auth or service addresses through `VITE_*` variables.
- Protected requests go through `authFetch`; do not bypass its bearer-token and refresh handling.
- Access and refresh tokens live in `localStorage`, shared by every tab; a refresh runs under the `uliss.token-refresh`
  Web Lock (a `localStorage` lease where Web Locks are missing) and stores its result only through `replaceTokens`.
  Chat drafts and pending turns stay per tab in `sessionStorage`.
- Native `EventSource` is not suitable for authenticated streams. Keep streaming on `authFetch` plus the reusable
  `ReadableStream` SSE parser.
- After chat streaming ends or fails, re-fetch server history and replace optimistic state with persisted truth.
- Abort an in-flight chat stream when its owning screen unmounts. The one exception: after a new chat's first turn
  ends, the rest of its stream (a late `title` event, bounded by the server's timeout) is read on its own.
- Mount onboarding once in `AppShell`, process server-provided steps in order, and respect the API's blocking flag.
  Preserve a usable skip action for optional profile completion.
- Empty product areas remain honest empty states; do not fabricate backend data from design mockups.

## UI and design-system rules

- Reuse `@uliss/design-system` components and tokens. Read the component's adjacent `.prompt.md` before use or
  modification.
- The Design System artifact "Uliss" (https://claude.ai/artifact/FRbUk8RgfNdLPZ3Dr2E1Sy) mirrors the design system and
  is downstream of code.
  Screens designed with it are proposals: build them from the real kit components, and add a missing component to the
  design system (with its `.prompt.md` and sync preview) before using it here.
- Use the relevant `PROT *` prototype as the design spec for new UI. Follow the
  [prototype access instructions](../lib/uliss-design-system/README.md#design-sources) for a Codex session without
  design access. Ask the user when the prototype conflicts with the current kit.
- Web-only changes (screens, routing, layout glue) do not require a design sync. See the
  [design-system sync rules](../lib/uliss-design-system/AGENTS.md#design-sync-design-sync).
- Keep the authenticated application full-bleed and responsive; mockup artboards are not runtime layout constraints.
- A modal (`Notice`, `Dialog`, drawers over the screen) keeps its size while its state changes: validation errors,
  hints, busy or recording states, enabled/disabled actions. Only opening a different step of a flow may change it.
  - Build the modal from fixed blocks (title, body text, fields, hint line, actions). Every text of one kind uses the
    same block in every state: the description, "Starting…" and an error all go into the body block.
  - A block is sized for its longest variant. When variants differ, bring them to a common size: shorten the longer
    text, extend the shorter one, or reserve the empty space. If a text does not fit its block, change the text or
    the block, never let the modal grow or shrink.
  - Actions may disappear, but their place stays: the modal never collapses because a button is gone.
  - When a modal has such states, a Playwright test compares its bounding box before and after each change (jsdom has
    no layout, so Vitest cannot check it).
- Preserve a CSS-driven desktop/mobile breakpoint. Do not add JavaScript `matchMedia` logic without a functional need.
- UI source uses 4-space indentation after formatting. Re-read a file if an external formatter changes it during
  editing.

## Testing workflow

- In the [agent-ready workflow](../../docs/WORKFLOW_GIT.md#agent-ready-workflow), run typecheck and applicable
  Vitest and Playwright regression checks before the exact-head Docker handoff. Use the shared review, CI, and
  approval rules. For other workflows, follow the sequence below.
- No TDD here: the web tests are too slow for red–green cycles. Implement the change and check it with `typecheck`,
  then ask for explicit permission to deploy for the user's manual UI check. After permission, run
  `./gradlew buildAllImages` and `docker compose -f infra/docker-compose.yml --profile full up -d`.
- After the user confirms the result in the UI, write the Vitest and Playwright tests for the changed behavior and run
  `test` and `build`; then run the code review and fix its confirmed findings, and only after that run locally the
  Playwright specs the task added or changed (`visual:test -- <spec file>`); commit the tests with the code (or as a
  follow-up commit of the same task).
- Never run the full visual suite or the specs of other touched screens locally (Docker emulates `linux/amd64` on
  Apple Silicon and takes many minutes), even in an epic's final task, unless the user asks. It runs in CI on every pull
  request (`visual-checks` in `.github/workflows/pr-checks.yml`): after the PR is opened, watch that job, and when it
  fails, download its `playwright-report` artifact (`gh run download`) and handle it as a failed visual test below.
- Inside an epic, a Playwright/visual test that fails because the task changes a screen that a later task of the same
  epic changes again may be skipped instead of updated:
  `test.skip(true, 'epic <epic-name>: re-enable in the final task')`. A screen changed only by the current task gets
  its tests and screenshots updated in that task. List every skipped test in the epic file with the task that skipped
  it. The epic's final task re-enables them all (no marker of the epic is left in `visual/tests`), updates screenshots
  with the user's approval, adds the deferred Playwright tests, and leaves the full visual run to CI.

## Verification

- Use `npm run typecheck -w @uliss/web` for TypeScript changes.
- Use `npm run build -w @uliss/web` for final module verification.
- Also verify the design-system package when changing shared component usage or exports.
- Do not run the Vite dev/preview server without explicit permission.
- When a frontend visual/snapshot test fails, inspect the expected, actual, and diff artifacts and identify the
  affected source and snapshot files. Tell the user which screens changed and what to review; wait for the user's
  explicit approval before changing expected screenshots. After approval, update only the approved failing titles with
  `visual:update -- --grep <title>`, rerun those exact titles with `visual:test -- --grep <title>`, then follow the selected workflow's publishing rules so
  CI can run the complete visual suite. Never change component geometry solely to match an outdated snapshot.
