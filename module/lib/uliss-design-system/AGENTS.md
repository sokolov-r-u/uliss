# Design-system instructions

Read the repository `AGENTS.md`, this module's `README.md`, and the consuming module guidance before editing the design
system.

## Invariants

- This directory is both npm package `@uliss/design-system` and Gradle module `:uliss-design-system`.
- React consumes TypeScript source directly through the package export. The Gradle jar packages built CSS and fonts for
  auth under `META-INF/resources/ds`.
- Keep CSS source split into the existing token files and imported through `src/styles.css`; do not introduce a second
  monolithic source of truth.
- Preserve relative font paths that work both from Vite and from `/ds/**` in the jar.
- Theme behavior is controlled by the documented `<html>` data attributes and CSS custom properties.
- Read a component's adjacent `<Component>.prompt.md` before using or changing it. Treat those files as behavioral
  design contracts, not auto-loaded agent instructions.

## Component rules

- Export public React components and types through `src/react/index.ts`.
- Keep component source and prompt documentation adjacent and update both when public behavior changes.
- Prefer shared tokens over one-off values. Preserve the intentionally square default geometry and explicitly documented
  circular exceptions.
- Use the committed component source, tokens and adjacent `<Component>.prompt.md` for existing components.
  The [Uliss artifact](https://claude.ai/artifact/FRbUk8RgfNdLPZ3Dr2E1Sy) mirrors that public surface.
- Read the matching `PROT *` prototype for new UI using the
  [prototype access instructions](README.md#design-sources). Confirm conflicts between the prototype and the
  current kit with the user.

## Design sync (`/design-sync`)

- Re-sync after a merged change to the public surface: components, props, exports, tokens, fonts, or `.prompt.md`
  files. Web-only changes, tests, and internal refactors with no visible or API change do not need a sync.
- Keep the required sync pending until the user explicitly requests it. Publish only through a session with
  the authorized Artifact tool and write access to the existing Uliss artifact. If that access is unavailable in
  Codex, follow the [handoff](../../../.design-sync/NOTES.md#codex-handoff).
- `.prompt.md` files ship verbatim to the design agent. Keep their examples compiling against the current props.
- Keep `.design-sync/previews/<Name>.tsx` in step with the API in the same change: add one for a new component,
  delete it for a removed one, and update stories when props or variants change.
- `.design-sync/preview-kit/Ground.tsx` and `.design-sync/conventions.md` mirror the body and focus rules of
  `module/web/src/app.css`; update them together.
- Follow the [local bundle preparation](../../../.design-sync/NOTES.md#preparing-the-local-bundle) and
  [publishing procedure](../../../.design-sync/NOTES.md#publishing-to-the-design-system-artifact-since-2026-11-17).

## Verification

- Use `npm run typecheck -w @uliss/design-system` for TypeScript changes (tests included through
  `tsconfig.test.json`; `tsconfig.json` stays the publish config without tests).
- Use `npm run test -w @uliss/design-system` (Vitest, jsdom) for component behavior: focus, keyboard, states.
- Use `npm run build -w @uliss/design-system` for CSS output.
- Use `./gradlew :uliss-design-system:jar` when resources or packaging change, and inspect the jar entries when path
  behavior is relevant.
- Also build the affected consumer (`@uliss/web` or `:auth`) when changing public components, tokens, exports, or
  packaged resources.
