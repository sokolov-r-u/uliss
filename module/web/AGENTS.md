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

- Complete applicable typechecking, Vitest, and build checks before handing off changes. Manual UI acceptance can
  follow automated checks. Ask for explicit permission before launching the application.
- Run all Playwright tests and generate visual baselines in GitHub Actions. The `visual-checks` job runs the full
  suite on every PR, including after approved baselines are pushed.
- For intentional changes, use the [targeted baseline generation procedure](README.md#visual-and-keyboard-harness).
  Inspect and obtain approval for the selected screenshots before committing them. Treat unexpected failures as
  regressions until their cause is understood.

## Verification

- Use `npm run typecheck -w @uliss/web` for TypeScript changes.
- Use `npm run build -w @uliss/web` for final module verification.
- Also verify the design-system package when changing shared component usage or exports.
- Do not run the Vite dev/preview server without explicit permission.
- For a failed `visual-checks` job, inspect its `playwright-report` artifact for the expected, actual, and diff
  images. Fix unintended changes in the source.
