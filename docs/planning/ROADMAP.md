# Roadmap

Major milestones on the way to the MVP. Completed milestones carry their completion date; planned milestones are
listed in their intended order, without dates. Domain concepts and rules (constellations, the sky, updates) are in
`DOMAIN.md`; detailed designs of individual items live in `TECH_DEBT.md` and task files.

## MVP

A closed beta for people we know, reachable from the public internet. Registration is by invitation only, so abuse
and cost protection, logging, backups, and monitoring are part of the MVP.

## Done

### Platform — 2026-08-20

Multi-module Gradle build with convention plugins and shared libraries (`database`, `exception`, `logging`,
`monitoring`, `security`, `validation`), library auto-configuration, Docker Compose for the full stack, minikube with
Skaffold, GitHub Actions CI, and JaCoCo coverage reports. Playwright runs in Docker since 2026-09-13.

### Authentication — 2026-07-12

`auth` is an OAuth2/OIDC authorization server with server-rendered sign-in and registration. The SPA uses the
confidential `uliss-web` client through the `:security` mediator: Authorization Code with PKCE, refresh-token rotation,
tokens in `sessionStorage`. Hardened on 2026-10-14: JDBC authorization storage, issuer checks, OAuth state, client
settings synced from configuration.

### Profile and onboarding — 2026-08-07

`user-service` owns profiles and serves `auth` over gRPC (user id and display name in the access token). New users go
through onboarding steps in the SPA after registration.

### Design system — 2026-10-13

`@uliss/design-system`: tokens, fonts, and React components ported from Claude Design, shared by the SPA and the
`auth` templates. Redesign on 2026-09-01; synced with the prototype on 2026-10-13.

### AI chat — 2026-10-08

Persistent chats in `note-service` with SSE streaming of replies, idempotent requests, backward pagination of the
history, an AI-generated title based on the first message with a first-message fallback
([#108](https://github.com/sokolov-r-u/uliss/pull/108)), Markdown rendering, and rename and delete. Chat turns run under
a lease with fencing (2026-10-14).

### Notes from chats — 2026-10-09

Summarize turns a chat into a note asynchronously through the transactional outbox. Related notes are retrieved with
pgvector embeddings (RAG) as secondary context; the title comes from structured model output. Note status is streamed
over SSE; the SPA has the notes list and note screen.

### Chats and notes linked — 2026-10-17

Chat lists follow the last activity (message, rename, Summarize). The context panel of a chat lists its notes, the
panel of a note lists the chats it was written from, and the chat delete dialog lists the notes that stay.

### Manual notes — 2026-11-08

A "+" on the Notes screen opens the note editor on an empty note; `POST /note/notes` creates it under an
`Idempotency-Key`. The Chats screen got the same "+". Existing ready notes can be edited
([#47](https://github.com/sokolov-r-u/uliss/pull/47)). Dirty forms guard navigation to a different pathname and warn on
unload. See the [coverage and follow-up](../TECH_DEBT.md#guard-unsaved-note-edits-against-in-app-navigation-web).

### Chat and note follow-ups

- Repeated Summarize can update the existing main note ([#43](https://github.com/sokolov-r-u/uliss/pull/43)) or
  create a separate note from new messages ([#115](https://github.com/sokolov-r-u/uliss/pull/115)). The separate
  note-page "Summarize again" action rewrites the note and is gated by `note-resummarize`
  ([#95](https://github.com/sokolov-r-u/uliss/pull/95)).
- Chat context uses ready summary notes with an overlap at the summary boundary and the messages after it. Long
  unsummarized tails are limited and summarized in chunks
  ([#116](https://github.com/sokolov-r-u/uliss/pull/116), [#118](https://github.com/sokolov-r-u/uliss/pull/118)).
- The profile compiled from notes is used in chat and summaries. Nightly refresh, deletion-triggered and manual
  rebuilds, and user-authored background and rules shipped in [#99](https://github.com/sokolov-r-u/uliss/pull/99),
  [#100](https://github.com/sokolov-r-u/uliss/pull/100), and [#101](https://github.com/sokolov-r-u/uliss/pull/101).
- Bounded public web search is available when the turn owner's `chat-web-search` flag is enabled or the user opts in
  for that message. See [#126](https://github.com/sokolov-r-u/uliss/pull/126),
  [#127](https://github.com/sokolov-r-u/uliss/pull/127), and the
  [rollout and evaluation follow-up](../TECH_DEBT.md#limited-web-search-in-chat-note-service).

## Before the MVP

### 1. Chats and notes

- Highest priority. Chat working memory: notes found by the chat's notes search are kept for the chat, so later turns
  see their current content without searching again and a search does not return what the chat already has. Today
  results live only within one turn. Design first: a cap and eviction for the kept items, how they reach the prompt,
  and the summary boundary. Check the repeated-search rate in the `notes search call` logs first.

- Edit a chat message: later messages are removed and the reply is generated again. Design first: edits before the
  summarized boundary, a reply still being generated, deleting versus marking messages, and regeneration of a
  completed reply. Failed or interrupted replies already support [retry](../../module/web/src/chat/ChatPage.test.tsx).
- Start a new chat from a note to expand on its topics; the note is the chat's starting context. Design first: how the
  note reaches the model and where notes produced by that chat are placed (for example, as child notes).
- Account settings backed by `user-service`.

### 2. Chat quality

- Address the user by display name in chat and summary prompts.

### 3. Constellations

A tree of constellations growing from the user, with any depth. A note lives in one or more constellations, one of
them main, or under another note; it may also have no place yet. The user picks the place before Summarize (or skips
it) and adds more constellations in the note's panel. One chat can produce several notes.

- Suggest a place: a button on a note asks the model which constellations fit it; the user accepts or rejects each
  suggestion.

### 4. Structured thoughts

Store a note's main and secondary thoughts as data, not only as rendered Markdown. Thoughts are the material for links
between notes.

### 5. Links between notes

Research and design first: how links are found, confirmed, and stored. Then the implementation.

### 6. Updates (basic)

One feed of two kinds of entries: notices for the user (for example, change your password, a background summary
finished) and system proposals to review (move a note to a more precise constellation, link two notes).

### 7. Sky

The graph view: the user in the centre, constellations, and notes as stars, with structural and link edges.

- Sky setting: a star in several constellations takes the colour of its main constellation or mixes the colours of
  all of them.
- Sky setting: how edges to secondary constellations are drawn (dashed or like the main one).

### 8. Search

Search across the user's notes.

### 9. Russian localization

The SPA, the `auth` pages, emails, and the language of AI replies and notes.

### 10. Abuse and cost protection

- Invitation-only registration; users can invite others.
- Daily LLM quotas.
- Rate limiting and brute-force protection at an edge proxy.
- Email verification.
- Password reset.

### 11. Production readiness

- Edge reverse proxy with TLS; service ports are not published.
- Logging without user content; production log levels; Dozzle restricted.
- Database backups with a tested restore.
- Monitoring and alerts: service health and LLM spend.
- Scalable note-status delivery instead of per-connection polling.
- Retention cleanup for terminal outbox events and summary requests.
- Account deletion.
- Production hygiene from `docs/TECH_DEBT.md` (Thymeleaf cache, non-root containers, onboarding backfill, HSTS) —
  mandatory before the release.

### 12. Product tour

An unobtrusive first-run walkthrough that highlights each area of the app and explains what it is for.

### 13. Closed beta launch

Squash Flyway migrations, deploy to production, and switch migrations to append-only.

## After the MVP

- Chat reply styles: let users choose how the assistant responds, for example concisely, seriously, enthusiastically,
  or with dry humor or sarcasm. Define each style through prompt instructions first, then evaluate whether a
  style-specific temperature improves it where the model supports temperature control.
- The system proposes additional constellations for a note through Updates.
- Sources of a chat reply (to think over; may move before the MVP): the notes found by the chat's notes search are
  shown under the reply and link to the notes. Needs a many-to-many link between an assistant message and notes
  (fragments of one note collapse into one link; removed with the note or the chat).
- Offline-first mobile app. The phone keeps all of the user's notes, constellations and links in a local database,
  reads only from it and syncs deltas: `GET /note/sync?since=<cursor>` returns changed rows and deletions since the
  cursor; local edits go through a queue with idempotency keys. Principles to keep from now on: the cursor is a
  server-assigned monotonic change number (`sync_seq` from a sequence), never `updated_at`; deletions leave a trace
  (tombstones or soft delete), never a silent hard delete; conflicts use the existing note `version` (409). Needs a
  public OAuth client with PKCE for the app (no client secret), tokens in Keychain/Keystore, an encrypted local
  database wiped on sign-out. AI features stay online-only. The SPA may later use the same sync API.
