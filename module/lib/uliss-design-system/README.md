# Uliss design system

`module/lib/uliss-design-system` is both npm package `@uliss/design-system` and Gradle module
`:uliss-design-system`. It is the shared visual source for the React SPA and the authorization server's Thymeleaf pages.

## Two consumers

The npm package exports React/TypeScript source directly from `src/react/index.ts`; Vite transpiles it as part of the
web application. It also exports `src/styles.css` and individual tokens.

The Gradle module runs the npm/PostCSS build and packages processed CSS and fonts beneath `META-INF/resources/ds` in its
jar. Spring Boot then serves those resources under `/ds/**` for auth. Relative font paths must therefore work both from
the source tree in Vite and from the jar resource layout.

The Gradle Node plugin currently downloads the project-pinned Node version declared in `build.gradle.kts`. The npm and
Gradle module versions are independent build metadata; changing either must be an explicit release/versioning task.

## Tokens and themes

`src/styles.css` imports seven token files: colors, typography, spacing, themes, motion, sky, and textures. CSS custom
properties are the shared contract between components and both consumers.

Themes use attributes on the document element:

- `data-ground`: `obsidian` or `void`;
- `data-accent`: `ochre`, `terracotta`, `patina`, or `bone`;
- `data-read`: `compact`, `regular`, `large`, or `larger`;
- `data-surface="login"`: auth-page overrides.

Defaults render correctly without attributes. Auth pins its login surface, while the SPA persists the user's appearance
attributes locally.

Self-hosted Source Serif 4 covers reading and UI text with Latin and Cyrillic subsets. Cinzel is the Latin display face.
Font paths are relative to the token CSS so they resolve identically in Vite and the auth jar.

## React components

Public components are grouped under `src/react/components` and re-exported from `src/react/index.ts`. Every component
has
an adjacent `.prompt.md` containing its variants and usage rules. Read that contract before using or changing the
component, and update it when public behavior changes.

Components use shared tokens and square geometry by default. Circular shapes are intentional local exceptions, not a
general rounding convention.

Interactive components use native controls and controlled values. Buttons forward standard button/ARIA attributes;
text fields are native inputs; Select is a keyboard-operated listbox; option cards, swatches, and step controls expose
radio/radiogroup state with a single tab stop. Notice and Dialog label themselves as modal dialogs. Dialog traps focus,
handles Escape and restores focus itself through the exported `useFocusTrap` hook; the overlay that hosts a Notice uses
the same hook. An Escape an inner control already handled (an open Select) does not close the overlay.

A note's emoji is chosen with `IconPicker` and `EmojiPicker`, a wrapper over `emoji-picker-element` (the one runtime
dependency, loaded on first open); the consumer serves the emoji data itself. `NoteTitle` shows a note's name with its
emoji, keeping an empty slot in lists so names align.

Motion is limited to tokenized colour changes, pending/twinkle states, notice entrance, and one explicit exception:
the mobile navigation drawer may enter horizontally using `--dur-drawer` and `--ease-drawer`. Other slide, bounce, and
skeleton motion remains unsupported, and reduced-motion disables nonessential animation and transitions.

## Interface language

The package ships the en/ru i18n core the SPA builds on (`src/react/i18n`): `Locale`, `resolveLocale` (the first
supported tag of `navigator.languages`, English otherwise), the `uliss_lang` cookie that carries an explicit choice
between the SPA and the auth pages, `plural` over `Intl.PluralRules`, typed `Dictionaries` (a translation must have
every key of the English source with the same parameters) and `LocaleProvider` / `useLocale` / `useMessages`.

Components keep their own strings in an adjacent `<Component>.messages.ts` and read them through `useMessages`; without
a provider they render in English, so previews and existing consumers are unchanged. A label passed as a prop always
wins over the translated default. `EmojiPicker` translates only the library's own labels: its emoji data and search
stay English. Cinzel has no Cyrillic, so under `lang="ru"` the sign-in surface's `--heading-font` falls back to the
text face; the wordmark stays Cinzel.

## Design sources

The original Claude Design project "Uliss Design System" (`f1d69f89-fcda-4e49-a0b2-d6ed9e9235d6`) holds the
`PROT *` prototypes for upcoming features. While the original workspace is accessible, read it without editing,
using `DesignSync get_file` in Claude Code. Standalone Claude Design closes on December 14, 2026.
[Anthropic's migration and export instructions](https://support.claude.com/en/articles/17440474-move-from-standalone-claude-design-to-claude)
explain how to retain project files and which discussions need to be saved separately.

If Codex lacks access, ask for a project export or a read-only handoff from a session with access. The handoff
should include the exact `PROT *` name and a source link or file path, the relevant screens and states, and
interaction notes covering transitions and edge cases. Capture any decisions that live only in project chats
or comments.
Use the handoff to agree the spec before implementing the affected UI. Ask the user about missing behavior or
conflicts with the current kit.

For existing components, use the committed source, tokens and adjacent `<Component>.prompt.md` files.
The [Uliss artifact](https://claude.ai/artifact/FRbUk8RgfNdLPZ3Dr2E1Sy) mirrors the package. Designs made with it
are proposals until the feature spec is agreed. See the [sync rules](AGENTS.md#design-sync-design-sync) for
when the mirror needs updating and the [runbook](../../../.design-sync/NOTES.md) for preparation and publishing.

## Verification

```bash
npm run typecheck -w @uliss/design-system
npm run test -w @uliss/design-system
npm run build -w @uliss/design-system
./gradlew :uliss-design-system:jar
```

When packaging changes, inspect the jar for the expected `META-INF/resources/ds/**` entries. When public components or
tokens change, also build the affected web or auth consumer.

The Gradle resource copy excludes hidden `.claude` service directories from both processed CSS and the independent font
copy. A packaging check must inspect jar entries, because a successful Gradle task alone does not detect stale
resources.
