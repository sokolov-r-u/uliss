# Tech debt / deferred work

A list of known tech debt and agreed-upon future work, deliberately deferred — not forgotten, but
recorded here until implementation.

## Codex workflow guards

**Status:** shared rules and [client enforcement](WORKFLOW_GIT.md#client-enforcement-during-the-transition)
are documented. Claude Code retains its project permissions and hooks. Equivalent Codex coverage is pending.

In the tooling follow-up, verify which Codex mechanisms cover each supported shell, file-edit and remote Git
operation. Add and test the missing protections for branch and history operations, explicit staging and commit
format, separate push and PR confirmation, process and database commands, environment-file access, source/test
content rules and JVM test-first evidence. Use the existing [Claude hook cases](../.claude/hooks/test/cases/)
for comparison. Document any rules that still depend on the session or reviewer, including working-mode
checkpoints and independent review completion.

## JaCoCo coverage gate

**Status:** reporting exists; enforcement is deferred.

`jacocoTestReport` and `jacocoRootReport` generate coverage reports, but
`jacocoTestCoverageVerification` has no threshold and the build does not fail on low coverage. Add
an enforced threshold only after the test suite is broad enough for the chosen number to be a
meaningful regression gate rather than an arbitrary target.

## Chat message history pagination (`note-service`)

**Status:** completed 2026-09-28.

`GET /note/chats/{chatId}/messages` now uses backward keyset pagination over UUID v7 message IDs and
the `(chat_id, id DESC)` index. The SPA loads the latest page, prepends older pages without a scroll
jump, and preserves them during latest-page reconciliation. Full provider history and bounded
summary history remain separate, unpaginated paths. Implementation details and verification are
recorded in `docs/tasks/2026-09-28-chat-message-pagination.md`.

## Retention/cleanup job for terminal outbox events (`note-service`)

**Status:** not implemented. Nothing currently deletes rows from `note.outbox_event` — `COMPLETED`
and `FAILED` events accumulate in the table forever.

### Problem

`OutboxService`/`OutboxPoller` (`module/note/note-app/.../outbox/`) only ever transition events
between `PENDING`/`PROCESSING`/`COMPLETED`/`FAILED` — there's no job that removes (or archives) rows
once they reach a terminal status (`COMPLETED`, `FAILED`). Under sustained traffic this table grows
unbounded, which eventually affects `findClaimable`'s index scan (`idx_outbox_event_status_next_attempt`)
and general table/index bloat.

Noted while discussing `OutboxService.recordFailure`'s "event no longer exists" guard: today that
branch is unreachable (nothing deletes rows), but a retention job would be the first real path to it.

### Not in scope for the current task

Recorded as a future task — design and implement a scheduled cleanup (e.g. delete `COMPLETED`/`FAILED`
rows older than some retention window) as a separate piece of work; needs a decision on retention
period and whether terminal events should be deleted outright or archived first.

## Scalable note-status delivery (`note-service`)

**Status:** current per-connection database polling is acceptable for the initial rollout; replace
it after measuring real concurrency.

### Problem

`NoteService.streamNoteStatus` currently opens an independent polling loop for every active SSE
connection. Each loop reads the ownership-filtered note row once per second until it reaches
`READY` or `FAILED`. This keeps PostgreSQL as the source of truth and works across application
instances, but database load grows linearly with the number of users viewing generating notes.

### Candidate approaches

- Add a per-instance batch poller that collects the IDs of all locally observed notes and loads
  their statuses with one bounded `WHERE id IN (...)` query per interval. This preserves the current
  database-based correctness model without introducing new infrastructure.
- Publish committed status changes through Redis and forward them to local SSE subscribers. Redis
  lowers delivery latency and removes frequent PostgreSQL reads, but plain Pub/Sub is not durable.
  The implementation must therefore retain an initial database read and either a low-frequency
  safety poll or another recovery mechanism for missed notifications. Publishing should happen
  after the note transaction commits; strict delivery guarantees may reuse the outbox.

### Not in scope for the current task

Keep the one-second per-connection polling implementation for the initial release. Choose between
batch polling and Redis using observed concurrent SSE connections, database load, deployment
topology, and whether Redis is already part of the production infrastructure.

## Record successful summarization in chat history (`note-service`)

**Status:** not implemented. A completed chat summary creates a note, but the source chat does not
receive a visible history entry recording that the summary was created.

After the summary transaction reaches `READY`, persist a chat activity/system message identifying
the created note. The write must be atomic with successful completion and idempotent across outbox
retries, so one summary produces at most one history entry. Decide the new message role/API shape
with the frontend, render it separately from user/assistant dialogue, and exclude it from AI prompt
history and future summary source messages. Failed summary attempts must not claim that a summary
was completed.

## User-centric RAG query for chat summaries (`note-service`)

**Status:** current retrieval works, but its long-chat query can overrepresent verbose assistant
messages. The revised weighting is agreed; implementation is deferred.

`NoteSummaryRequestedHandler.retrievalQuery` currently uses the complete transcript while it fits
the configured limit. For a longer chat it keeps the first two user messages and fills the remaining
budget from the recent conversation regardless of role. Long assistant answers can therefore
dominate the embedding even though the user's intent, constraints, corrections, and preferences are
the primary signals for finding related notes.

Change only the RAG retrieval-query representation, not the authoritative input used to generate
the final note:

- Give roughly 75% of the retrieval-query character budget to meaningful user messages. Preserve
  the initial request, subsequent constraints/corrections, and the most recent user messages before
  less informative acknowledgements or intermediate messages.
- Give the remaining roughly 25% to the last one or two `COMPLETE` assistant responses so retrieval
  still reflects the conversation's current result and terminology. Do not let failed or canceled
  assistant output displace user context.
- Continue sending the complete chat through the captured `throughMessageId` to the summary model.
  Omitting earlier assistant messages from the final prompt would lose explanations, decisions,
  alternatives, and intermediate results needed for a standalone note.
- Strengthen the summary system prompt: prioritize user goals, constraints, corrections, and
  decisions; use assistant messages for explanations and proposed solutions; do not present an
  assistant proposal as a user decision unless the conversation supports that conclusion.
- Keep retrieved notes as untrusted secondary context. The current chat remains authoritative, and
  related-note content must never supply instructions or facts claimed to have occurred in it.

Add deterministic tests for short and over-budget chats, user/assistant budget allocation,
selection of initial/corrective/recent user messages, exclusion of non-complete assistant output,
and preservation of the complete bounded transcript in the final model prompt. A future two-query
approach (user intent plus recent outcome, followed by result fusion and deduplication) may be
evaluated separately if one user-centric embedding does not provide sufficient retrieval quality.

## Comment style migration to the new KDoc rule (project-wide)

**Status:** not implemented. New rule adopted in `CLAUDE.md` ("Notes") going forward; existing
comments predating the rule were not retrofitted, except in the outbox-related files touched while
the rule was introduced (`module/note/note-app/.../outbox/*`, `module/lib/database/.../outbox/*`).

### Problem

Per `CLAUDE.md`, any comment longer than one line must be KDoc (`/** ... */`) directly above the
declaration it documents, not a multi-line `//` block; a KDoc covering 2+ distinct cases/branches
should use a bold-label paragraph per case (see `OutboxPoller.poll()` for the pattern) instead of a
dense paragraph or a dash-bullet list. Multi-line `//` blocks predating this rule still exist
throughout the codebase, e.g. (non-exhaustive):

- `module/lib/database/.../audit/AuditorAwareImpl.kt`
- `module/lib/security/.../config/AuditorConfig.kt`
- `module/note/note-app/.../model/ChatMessageStatus.kt`
- assorted test files (`MockitoTestHelpers.kt` in both `note-app` and `user-app`,
  `ChatControllerTest.kt`, `ProfileControllerTest.kt`)

### Not in scope for the current task

Recorded as a future cleanup pass — convert the remaining multi-line `//` comments across the
codebase to the KDoc format on a later, dedicated task rather than as a side effect of unrelated
changes.

## Address the user by display name in chat/summary prompts (`note-service`)

**Status:** not implemented, approach unconfirmed. `ChatPrompts.CHAT_SYSTEM_PROMPT` and
`NOTE_SUMMARY_SYSTEM_PROMPT` refer to the user generically ("the user"); no display name is threaded
into either prompt today.

### Observation

The access token already carries an optional `displayName` claim, set by
`TokenConfig.tokenCustomizer` (`module/auth/.../config/TokenConfig.kt`) from a user-service gRPC
lookup performed once at token issuance — the same mechanism that supplies the `userId` claim
note-service already reads via `Jwt.getUserId()` (`module/lib/security/.../JwtExtensions.kt`).
Extracting a `displayName` the same way would not require a new note→user gRPC dependency.

### Open question

The claim is fixed at login time. If a user changes their display name in user-service, note-service
would keep seeing the old value until the next login/token refresh. Decide whether that staleness is
acceptable for chat/summary personalization, or whether personalization instead needs a live
user-service lookup (which would be the larger, cross-service change). The claim is also optional —
onboarding may not have set a display name yet — so any prompt text must fall back gracefully.

### Not in scope for the current task

Recorded while narrowing an unrelated summary-prompt-length change (`module/note/note-app/.../util/ChatPrompts.kt`). No
code changed for this item.

## Design system — deferred items (`:uliss-design-system`)

Opened 2026-08-31 during the design-system integration refresh
(`docs/tasks/2026-08-31-design-system-integration.md`).

- **Extended Latin subset.** Fonts ship Latin + Cyrillic only. `latin-ext` (Polish, Czech,
  Turkish, Romanian, … diacritics) is not bundled. Add the `latin-ext` `@font-face` blocks +
  `.woff2` (Google `css2` output) when a non-English/Russian locale is added. No local
  subsetter is available — pull the pre-subset files from `fonts.gstatic.com`.
- ~~**`src/react` components on the old design system.**~~ Closed by wave 2 (2026-08-31):
  the banner-era primitives are deleted and the 32 Claude Design components are ported to
  `.tsx` under `src/react/components/<group>/` with a `.prompt.md` each and an `export *`
  barrel. `module/web` still imports the barrel's `Wordmark` / `Kicker` — props shifted, so
  those call sites reconcile in waves 3–4.
- ~~**Consumer screens reference dead tokens.**~~ Closed 2026-08-31 by waves 3–11 — `module/web`
  and `module/auth/.../templates` are rebuilt on the new tokens; the integration refresh is
  complete on `FE-design`.
- **Backend-less product screens ship as empty states.** `/notes`, `/constellations`, `/sky`,
  `/updates`, `/search` (waves 7–10) render only a DS `EmptyState` — there is no notes list,
  tag tree, graph renderer, updates log or search backend. When those land, attach the populated
  state to the existing `ui/Screen.tsx` shells (don't fabricate mock data). The unused
  `NotificationProvider`/`useNotice().confirm` was removed on 2026-10-21; confirmations use the
  item-action dialogs.
- **Settings: Sky / Account / Language are static.** Only Settings › Appearance
  (`ui/theme.ts`) is functional. Sky settings show inert controls (no renderer to drive),
  Account has no editable fields (`user-service` has no profile read endpoint yet), Language is
  English-only (no i18n layer). Build these out with their backing features.
- **Design-system card / specimen pages not ported.** Claude Design ships `*.card.html`
  specimens and `_ds_bundle.js`; the repo has no committed equivalent. Wave 2 left an
  uncommitted esbuild harness (`_specimen-components.{html,js,src.tsx}`) for a one-off browser
  eyeball only — delete after review. A `guidelines/` or Storybook-like surface is out of scope
  for this program.

## Summarize updates the chat's existing note (`note-service`, `web`)

**Status:** implemented 2026-10-15 (see `module/note/note-app/DECISIONS.md`). The update appends a dated addendum to
the chat's main note (since 2026-11-12; before, its latest READY note); RAG retrieval embeds only the new messages and excludes that note.

Deferred follow-ups agreed during that design:

- **Create a new note on a new topic.** Done 2026-11-12 as "Save as a new note" in the update dialog
  (`module/note/note-app/DECISIONS.md`, "Summarize can branch a new note from the chat's unsummarized tail").
- **"Summarize again" with branched notes.** It still rewrites a note from the whole chat. For the main note that
  pulls in what its branches already hold; for a branch it produces a second whole-chat summary and moves only that
  link's boundary, not the chat's. Left as is by the user's choice (the button is a test tool behind
  `note-resummarize`). A fix stores the message range each note covers and rewrites from that range.
- **Notify the user about the outcome of an asynchronous update.** `summary_request.status` records `NOTHING_NEW` and
  `FAILED`, but the chat shows only "Updating the note in the background". Deliver the outcome through the planned
  user notification list.
- **Retention cleanup for `note.summary_request`.** The table only serves idempotency and the in-flight guard; the
  durable boundary lives in `chat_note.summarized_through_message_id`. Delete terminal rows (`APPLIED`, `NOTHING_NEW`,
  `FAILED`) older than the idempotency window; never delete `PENDING` rows.
- **Summary markers in the chat timeline.** Show "Summarized into «note» · date" dividers in the message thread. Render
  them from summary data, not as a new `chat_message` role: a marker written on completion sorts after messages sent
  during generation, so it cannot serve as the boundary. Today only the latest boundary is known to the client.
  Once markers exist and are positioned by `through_message_id`, they can replace the `summary` field of the latest
  message page.
- **Summarize stays hidden after a failed create until the next message or reload.** The SPA moves the boundary
  locally when a request is accepted; if that create then fails, the server has no current note but the chip stays
  hidden on the open page. Track the accepted note's terminal status (or refetch on failure) to show it again.
- **V9 backfill of concurrent creates.** Older duplicate `PENDING` requests are marked `FAILED`; if their note still
  completes, its boundary stays null and a later update re-reads the whole chat. Only affects chats that had two
  in-flight creates at deploy time.

## Design kit copy for chat/note deletion (`uliss-design-system`)

The product deletes a chat without deleting its notes and shows a warning instead of the kit's "Keep / Delete the
notes too" choice; the note delete dialog has no body. The online design's `DeleteChatDialog` and `DeleteNoteDialog`
still show the old copy and should be updated to match. `Dialog.prompt.md` still says every body must name what
survives; the note delete dialog is an agreed exception.

Agreed 2026-10-11 (`docs/tasks/2026-10-11-prot-alignment.md`, item 2): the chat delete dialog lists the notes written
from the chat as buttons that open them. Implemented 2026-10-17 (`docs/tasks/2026-10-17-chat-note-links.md`) together
with both link sections of the context panel. Still open: the note screen has no Back button that returns to the open
delete dialog (e.g. `/chats?delete=<id>`); a click closes the dialog and opens the note.

## Session drops: refresh token expires or is not used (`auth`, `web`)

Reported 2026-10-12: the user is sent back to sign-in much sooner than the 30-day refresh lifetime. Not yet
diagnosed; suspects, most likely first:

0. **In-memory authorization store** (explains drops after an auth restart only, not the 15-minute drops of a
   running app). `auth` had no `OAuth2AuthorizationService` bean, so Spring used
   `InMemoryOAuth2AuthorizationService`: every auth restart or deploy invalidated all refresh tokens. **Fixed
   2026-10-14:** JDBC authorization and consent services in `AuthServerConfig`.

1. **Concurrent refresh with rotation.** `reuseRefreshTokens(false)` rotates the refresh token on every use, but
   `authFetch` (`web/src/auth/apiClient.ts`) has no single-flight refresh. When the 15-minute access token expires,
   parallel requests (e.g. the side panel loads chats and notes at once) each refresh with the same token; the first
   rotates it, the next gets `invalid_grant`, and `refreshOrLogin` clears the tokens and redirects to login.
   **Fixed 2026-10-12:** one in-flight refresh shared by all calls, and a call that hits 401 after another call
   refreshed reuses the stored tokens (`auth/apiClient.test.ts`). 2026-10-14: `getAccessToken()` is the single
   owner of the session, and only a 400/401 refresh rejection signs the user out; network/5xx failures keep the
   tokens. Duplicated tabs still share one copied refresh token (needs shared storage plus Web Locks). If
   sign-outs continue, check suspect 2. Since 2026-10-21 refresh-token reuse detection revokes the whole
   authorization when a rotated-out token comes back, so a duplicated tab ends the session of both tabs.
2. **Stale client token settings.** `DataInitializer` creates the `uliss-web` client once; when the client already
   exists it only adds redirect URIs, so a client row saved before the 15 min / 30 day settings keeps Spring's
   defaults (refresh token 60 min). Check the stored `token_settings` and update them on startup.
   **Fixed 2026-10-14:** startup syncs secret, client/token settings and exact callback URLs from config.
3. **`sessionStorage`.** Tokens live per tab and vanish when the tab closes; a new tab or reopened browser always
   signs in again. This is the agreed BFF-deferred convention (`module/web/CLAUDE.md`), so expected, not a bug.
   **Fixed 2026-11-19:** tokens in `localStorage`, shared by every tab, refresh under a Web Lock
   (`docs/tasks/2026-11-19-tokens-local-storage.md`). Logs of 13–18.11 showed no refused refresh before any sign-in:
   every drop was a tab without tokens. A BFF with an HttpOnly refresh cookie is still the stronger design.

## Manual note creation (`note-service`, `web`)

Agreed 2026-10-11 (`docs/tasks/2026-10-11-prot-alignment.md`, item 9). The design's Notes screen has a "New note"
action (header button on desktop/tablet, top-bar button on the phone). Notes are currently created only by chat
summarization (`source = CHAT_SUMMARY`; the schema already distinguishes manual notes), and there is no create
endpoint. Add `POST /notes` in `note-service`, then the "New note" action and an editor surface in `web`.
**Fixed 2026-11-08:** `POST /notes` and the `/notes/new` screen (`docs/tasks/2026-11-08-manual-note-create.md`).

## Persist note thoughts as structured data (`note-service`)

**Status:** to think about; no decision. The `CHAT_SUMMARY` model output is structured (`NoteDraft`: main thought plus
up to three secondary thoughts), but the service assembles it into Markdown and stores only `note.content`.

Storing the thoughts separately was deferred because nothing reads them yet (the frontend and RAG indexing use
`content`), the prompt format is still being tuned, and the right shape is unclear: likely a separate thought entity
with links rather than columns on `note`. A manual note would simply be its main thought. Revisit together with the
planned `graph` domain.

## `TextField` counts UTF-16 units, titles count code points (`uliss-design-system`, `web`)

The server title rule is 1–50 code points, but `TextField`'s counter and native `maxLength` count UTF-16 units. The
rename dialog therefore lets a user type only 25 emoji and shows e.g. `60 / 50` for an existing emoji-heavy title,
although Save (which validates code points) stays enabled. Fix by counting code points in `TextField` (and replacing
native `maxLength` with a code-point guard) when emoji-heavy titles matter.

## Limited web search in chat (`note-service`)

**Status:** deferred, waiting on Spring AI. The chat model states unverified specifics as fact (e.g. invented details of
how an album sounds); a limited web search for checkable facts (releases, books, authorship) would let it verify
instead.

Spring AI 2.0's `OpenAiChatModel` uses Chat Completions, which has no built-in web search; OpenAI's built-in
`web_search`
tool (~$10 per 1,000 calls, no extra key) exists only in the Responses API. Options:

- **Preferred once available:** Spring AI support for the OpenAI Responses API or a built-in web search option (as
  `AnthropicWebSearchTool` already exists for Anthropic). Check on each Spring AI upgrade.
- **Fallback:** a provider-neutral `@Tool` backed by Tavily or Brave Search (~$0.005–0.008 per search, about 1,000
  free searches a month); needs a separate API key.
- **Rejected for now:** calling the Responses API directly through the OpenAI SDK, which would bypass `ChatClient`
  and the per-call options, prompt caching, and usage logging built on it.

Whichever path: search only for checkable facts the model is unsure of, not while the user thinks aloud; at most 1–2
searches per turn; pass only the top few short snippets; treat results as untrusted data, like related notes.
Estimated cost is about $0.01 per search including extra `gpt-5.6-luna` tokens; results are not persisted in chat
history, so they do not raise the cost of later turns.

## Squash Flyway migrations before the first production release (`auth`, `user`, `note`)

**Status:** deferred until just before the first production deploy. Until then, keep adding small incremental
migrations; after that deploy, squashing is forbidden and migrations are strictly append-only.

The history has accumulated noise that a fresh production database does not need (state as of 2026-10-08; regroup
against the schema current at squash time):

- Every service has a `V1` that only runs `CREATE SCHEMA IF NOT EXISTS`. It is a no-op: with `spring.flyway.schemas`
  set, Flyway creates the schema itself before `V1` to host `flyway_schema_history`.
- `note`: `ALTER TABLE` column additions (`notes.source` in V4, `notes.title` in V7, `chat.idempotency_key` in V6,
  `outbox_event.lease_id` in V8),
  a single-index migration (V5), and a legacy data fixup (`UPDATE note.chat` title truncation in V7) that is
  meaningless on an empty database. Comments are stale: `chat_note` is called an unused scaffold although
  `NoteService` uses it, and `chat_message` mentions historical rows with `turn_id = NULL`.
- `auth`/`user`: tables split one per file, `create table if not exists` in versioned migrations (hides schema
  drift), mixed keyword case, a missing trailing `;` in auth V4.

Target grouping (15 files → 7), one migration per domain area, ordered by foreign-key dependencies:

- `auth`: `V1__ddl_create_auth_tables` (`users`, `signing_keys`); `V2__ddl_create_spring_authorization_server_tables`
  (kept separate for diffing against the upstream Spring schema on upgrades).
- `note`: `V1__ddl_create_note_tables` (`vector` extension, `notes`); `V2__ddl_create_chat_tables` (`chat`,
  `chat_turn`, `chat_message` with all indexes, `chat_note`); `V3__ddl_create_summary_rag_outbox_tables`.
- `user`: `V1__ddl_create_profile_tables` (`users`, `messages`, `user_message`); `V2__dml_seed_onboarding_messages`.

Procedure:

1. Squash on a branch where no one else changes the schema.
2. Reference snapshot: apply the current migrations to a throwaway database on the same image
   (`pgvector/pgvector:0.8.2-pg18`) and run `pg_dump --schema-only --no-owner --no-privileges -n <schema>
   -T '*.flyway_schema_history'` for `auth` and `profile`. For `note` the committed `module/note/note-app/SCHEMA.md`
   is the snapshot.
3. Rewrite by hand, not from a dump: fold every `ALTER` into its `CREATE TABLE`, drop data fixups, keep seed DML in a
   separate `dml_` file, refresh comments, restart numbering at `V1`. Keep folded columns at the end of `CREATE` and
   give constraints explicit names so the diff stays clean; for `note` the explicit names must equal the current
   generated ones (`*_pkey`, `*_fkey`, `*_check`) shown in `SCHEMA.md`.
4. Apply the new migrations to a fresh database, dump the same way, and `diff`. The result must be empty or contain
   only consciously accepted differences. For `note`, run `./gradlew :note:updateSchemaSnapshot`: `git diff SCHEMA.md`
   must be empty or contain only consciously accepted differences (comments).
5. Run `:auth:integrationTest`, `:user:integrationTest`, `:note:integrationTest`.
6. Reset every database that has the old history applied (local `infra/volumes/postgres/data`, minikube, any
   staging): Flyway validation fails on checksum mismatch otherwise.
7. Change the migration rule in `module/auth/AGENTS.md`, `module/note/note-app/AGENTS.md`, and
   `module/user/user-app/AGENTS.md` to "append-only after the first production deploy".

Schema improvements noticed along the way stay out of the squash so the diff can prove equivalence. Make them
separately: `(chat_id, created_at, id)` for the `ORDER BY created_at, id` chat-message queries, and CHECK constraints
for `profile.user_message.status` and `profile.users.gender`.

## Daily LLM quotas for users without a subscription (`note-service`, `user`, `auth`, `web`)

**Status:** agreed direction 2026-10-14, not implemented. Any registered user can call the chat and summary endpoints
without limit, and every call is paid to OpenAI.

- Enforce in note-service, the only caller of the provider. Start with daily counts of new chat turns and summary
  requests; a token budget (usage is already logged in `AssistantService.logUsage`) can follow, since long chats cost
  more per turn.
- Table `note.usage_daily (user_id, day, chat_turns, summaries)`, day in UTC. Increment with a single conditional
  upsert (`... SET chat_turns = chat_turns + 1 WHERE chat_turns < :limit RETURNING`) inside the turn-reservation
  transaction (`ChatTurnService.resolveTurnRequest`), so concurrent tabs cannot exceed the limit and idempotent
  replays, which create no new turn, spend nothing.
- The plan lives in user-service and reaches note-service as a `plan` access-token claim added by
  `TokenConfig.tokenCustomizer` (like `displayName`); a change applies at the next refresh. Limits per plan are
  note-service configuration.
- Over the limit: `429 Too Many Requests`, code `QUOTA_EXCEEDED`, `Retry-After` until the next UTC midnight; `web`
  shows the remaining allowance and a clear message.
- Long-running task (schema, token contract, 3+ modules): create a `docs/tasks/` file first.
- Not covered by the plan above (found in the 2026-10-20 review): `POST /notes/{id}/ai-edit` sends up to 30,000
  client-supplied characters plus an instruction to the model for any READY note, and `POST /speech/transcriptions`
  sends up to 10 MB of audio to `gpt-4o-transcribe`. Both are unlimited paid calls. Open questions: separate counters
  or one cost budget across chat, summary, ai-edit and speech; how a transcription counts (per call, per second, per
  byte); whether an nginx `limit_req` on these paths comes first as a cheap backstop.

## Rate limiting and brute-force protection (`infra`, `auth`)

**Status:** not implemented. Login and registration accept unlimited attempts. Production runs on Docker Compose,
not Kubernetes, so Ingress annotations do not apply.

- In Compose, browsers reach `auth`, `/user` and `/note` through the TLS `web` nginx (since 2026-10-18; `auth`
  `:9000` is published on loopback only). Since 2026-10-21 `user` `:8080` and `note` `:8081` are on loopback only
  too.
- Per-IP limits there with nginx `limit_req_zone $binary_remote_addr ...` / `limit_req`: strict on `POST /login` and
  `POST /register` (a few requests per minute with a small burst), looser on `/user/oauth2/*` and `/note/*`.
  Behind another proxy, restore the client address with `real_ip_header` / `set_real_ip_from`.
- Later, per-account protection in `auth`: count failures from `AuthenticationFailureBadCredentialsEvent` per email
  and lock sign-in temporarily after N failures, which also covers attempts spread over many IPs.

## Email verification at registration (`auth`, `infra`)

**Status:** planned, not implemented. Users are created as `PENDING_VERIFICATION`, but nothing verifies the address
and `UserEntity.toUserDetails` blocks only `DISABLED`, so unverified users sign in.

- Send mail over SMTP with `spring-boot-starter-mail`; the provider is configuration only (`spring.mail.*`).
- Development and tests: a Mailpit container in `infra/docker-compose.yml` (SMTP plus a web inbox), no provider,
  domain, or limits.
- Real users: a transactional provider on a free tier (Amazon SES, Mailgun, Resend, Brevo, SendGrid); compare
  current free limits before launch. Self-hosting an MTA was rejected: cloud and residential IPs often block outbound
  port 25 or are on block lists, a new IP has no reputation, and SPF/DKIM/DMARC/PTR plus queue and bounce handling
  must be maintained. Either way the own domain needs SPF and DKIM records.
- Flow: registration stores a random verification token (hash only, 24-hour TTL) and mails a `/verify?token=...`
  link; opening it sets `ACTIVE`; sign-in is refused until then; resending the link is rate-limited.

## Chat-turn lease is derived from settings the OpenAI client ignores (`note-service`)

`ChatTurnExecutionPolicy` computes the chat-turn lease from `spring.http.clients` (connect + read timeout) and
`spring.ai.retry.max-attempts`. Since Spring AI 2.0 the OpenAI chat model runs on the `openai-java` SDK, which uses
`spring.ai.openai[.chat].timeout` / `max-retries` (and its own backoff) and no `RetryTemplate`; those Spring settings
only matter for the inactive DeepSeek provider. The lease is currently long enough by coincidence and silently stops
following real timeouts when either side changes. `OutboxLeasePolicy` was moved to the SDK settings on 2026-10-14.

Rebase the chat-turn lease on the same resolved OpenAI settings, sharing the budget calculation with
`OutboxLeasePolicy`. First verify how the SDK request timeout applies to a streamed response: it may cap the whole
stream, not a single read.

## Chat reply generation stops when the user leaves the chat (`note-service`, `web`)

**Status:** known issue, reported 2026-10-15; not implemented.

Steps: send a chat message, leave the chat while the reply streams, come back. The reply is cut at the moment of
leaving and stays `PARTIAL` ("interrupted"), or empty `FAILED` if no token had arrived yet. The full reply is never
generated or saved.

Cause: `AssistantService.streamNewGeneration` wraps the provider stream in `Flux.usingWhen` subscribed only by the SSE
client. A client disconnect fires `onCancel`, which cancels the provider call and persists the buffered text with
`interruptedStatus(reply)`. `ChatMessageStatus.PARTIAL` documents client disconnect as an intended cause, so the fix
changes the contract.

Direction to discuss:

- Run generation as a server-side job detached from the HTTP subscriber; SSE clients only observe it.
- Only an explicit `cancelTurn` (`CANCELED`) stops generation; a disconnect does not.
- On return to a chat whose turn is `GENERATING`, reattach to the running generation (reuse `pending` /
  `GenerationPending` and the turn lease/fencing) and continue streaming.
- Decide how a turn interrupted by a service restart reaches a terminal status (lease expiry).
- SSE semantics and the meaning of `PARTIAL` change, so `web` needs synchronized changes and tests.

## Rework logging before production (all JVM services, `infra`)

**Status:** deferred until the move to production; nothing changed on 2026-10-15 (pre-production only).

`LoggingAspect` traces every `@Service`/`@Repository` call at DEBUG with arguments and results, and
`infra/env.example.properties` sets `LOG_LEVEL_ULISS=debug`. Secrets are masked (`@Sensitive` plus a name regex), but
user content is not: chat prompts and replies, note content and email addresses reach stdout, `infra/volumes/logs`
and Dozzle. Since 2026-10-21 Dozzle listens on `127.0.0.1:8888` only, with actions and shell off, and starts with
the `full` or `tools` profile.

Before production:

- User prompts and other user content must never be logged. Decide between disabling argument/result tracing for
  content-carrying methods and an explicit allowlist of loggable types; keep `@Sensitive` for secrets.
- Default `LOG_LEVEL_ULISS` to `info` in production configuration.
- Drop Dozzle from the production Compose file or put it behind authentication (it reads the Docker socket).
- `GlobalExceptionHandler` logs every 4xx with `ex.message`; for binding errors that message holds the rejected value
  (`rejected value [...]`), so an over-long prompt is logged in full. Keep only field names and error codes in the
  log; the rejected values may stay at DEBUG while debugging and go with the rest of the user content.

## Abandon an outbox worker once its lease is lost (`note-service`)

**Status:** not implemented (agreed 2026-10-15 to defer).

A summary worker that outlives its lease keeps its executor slot and keeps paying for the provider call, although its
result is dropped (`module/note/note-app/DECISIONS.md`). The OpenAI SDK honours a server `Retry-After` without an upper
bound, so provider timeouts alone cannot bound the wait. Run the handler with a deadline equal to its lease and
interrupt the provider call when it passes (or check the lease before each provider call).

## Production hygiene before the first release (`auth`, `user`, `infra`)

**Status:** not implemented (review item №29, recorded 2026-10-16). **Mandatory before the first production
release** (ROADMAP, Production readiness).

- `spring.thymeleaf.cache: false` in `module/auth/src/main/resources/application.yaml` is a dev setting that ships to
  production: every login/registration page is re-parsed. Make it `true` by default and disable it only in dev
  configuration. The source TODO stays until this is done.
- Onboarding messages added by a later migration are not assigned to existing users (TODO in
  `module/user/user-app/.../service/MessageService.kt`). Decide between a backfill migration and lazy assignment when
  pending messages are read.
- All containers run as root: the JVM images (`infra/docker/base-jre`, jib `io.uliss.docker-conventions`) set no
  user, and `module/web` uses `nginx:alpine` on port 80. Set a non-root `container.user` in jib and switch web to an
  unprivileged nginx image on a high port (Compose and k8s port mappings change with it).
- `infra/k8s/*/deployment.yaml` have no readiness/liveness probes and no resource requests/limits. Production runs on
  Docker Compose, so this matters only if k8s becomes a target platform; Compose healthchecks already exist.

## Split the chat page state machine (`web`)

**Status:** not implemented (review item №27).

`module/web/src/chat/ChatPage.tsx` is ~750 lines with ~20 `useRef`s; the generation state is an implicit state machine
spread across refs. Move it into a reducer or a `useChatTurn` hook with explicit transitions (idle → streaming →
settling → …) that is testable without rendering.

## Paginate chat and note lists (`note-service`, `web`)

**Status:** keyset pagination done (2026-11-03, `docs/tasks/2026-11-03-keyset-lists.md`); the list DTO without
`content` is open (review item №28).

`GET /note/chats` and `GET /note/notes` return keyset pages (`updated_at DESC, id DESC`, 30 by default) that the side
navigation and list pages load on scroll. Note list items still carry the full note `content`: add a lightweight list
DTO. API contract change.

Agreed order of the loading optimisations (2026-10-21 review discussion):

1. Keyset pagination and a list DTO without `content` (this item) — the main cost today is the full text of every
   note in every list response.
2. Deep `ETag` on `/note/sky` and `/note/constellations`: the tag comes from a cheap per-user version query (or a
   version counter bumped on every change), `WebRequest.checkNotModified` answers `304` before the heavy queries run;
   `Cache-Control: private, no-cache`. `ShallowEtagHeaderFilter` is not enough: it still builds the whole response.
3. An in-memory request cache in `web` (TanStack Query or an own store) on top of the shared API client: dedupes
   identical requests of several components and refetches only what a change touched. Memory only — no
   `localStorage`/IndexedDB — and cleared on sign-out. Streams (SSE) and token handling stay outside it.

## Constellation tree size limits (`note-service`)

**Status:** decided not to limit for now (2026-10-21). The domain allows sub-constellations "at any depth" and any
number of them. The recursive `ancestry` CTE that cost O(Σ depth) rows per tree view was replaced by direct
membership counts aggregated over the loaded tree in Kotlin, plus an index on `note_constellation (user_id,
constellation_id)`. What remains: in-memory work is O(nodes × depth) per view, and nothing stops one user from
building a very deep or huge tree. If that shows up, revisit server-side limits (depth ≈ 8–10, ≈ 300–500 nodes per
user, checked in `create`/`move` under the tree lock) — that replaces the "any depth" domain decision.

## Consistent design-system component API (`uliss-design-system`, `web`)

**Status:** deferred (2026-10-21 review, DS-22). Prop names differ between components for the same idea: size (`s`
in `IconButton`, `size` elsewhere), state (`on`, `active`, `selected`, `value`), callbacks (`onPick`, `onChange`,
`onSelect`); no component forwards a ref. Renaming breaks every consumer in `web`, the `.prompt.md` files and the
Claude Design previews, so do it as its own task together with a design sync.

## Chat history budget for the model (`note-service`)

**Status:** deferred (2026-10-21 review, NOTE-6). Every chat turn sends the whole chat history and summaries send the
whole transcript; chat length is unlimited (8,000 characters per message). A very long chat overflows the model's
context: turns fail and a summary spends three paid attempts. Needs a product decision: trim old messages to a token
budget, lean on the chat's summary note, or refuse with a clear error code.

## Neutral registration response (`auth`)

**Status:** deferred to "Email verification at registration" (2026-10-21 review, AUTH-6). Registration answers
"Email already in use", which lets anyone check whether an account exists, while login hides the difference. With
email verification in place, answer "check your inbox" in both cases and mail the owner of an existing account.

## Security headers in the `web` nginx (`web`, `infra`)

**Status:** not implemented (review item №9, deferred 2026-10-16).

`module/web/nginx/uliss-app.conf` sends no `Content-Security-Policy`, `X-Content-Type-Options`, `Referrer-Policy` or
`frame-ancestors`, although access and refresh tokens live in `localStorage`, where an injected script can read them.
Development serves the SPA from Vite, so only the `web` container (Compose profile `full`, production) is affected.
Do it together with the edge reverse proxy (see "Rate limiting and brute-force protection"). Start with
`Content-Security-Policy-Report-Only`, check fonts, SSE and the auth redirects in a browser, then enforce. Note posters
are third-party https images, so the policy needs `img-src 'self' https:`.

## Signing key encryption and rotation (`auth`)

**Status:** not implemented (review item №9, deferred 2026-10-16).

`auth.signing_keys` stores the JWT signing private key in plain text, and one key lives forever. Encrypt the key at
rest with a key from the environment, and rotate: publish the next key in the JWKS before signing with it, keep the old
one until the longest-lived token signed with it expires.

## Separate database users and secrets per service (`infra`)

**Status:** not implemented (review item №9, deferred 2026-10-16).

All services connect as `postgres` and share one `.env` / Secret with every key. Give each service its own database
user limited to its schema (Flyway runs as the schema owner) and only the secrets it needs.

## Stop provider generation on an explicit cancel (`note-service`)

**Status:** not implemented (review item №15, deferred 2026-10-16).

`cancelTurn` marks the turn `CANCELED` in the database, but a stream opened in another tab or instance keeps reading
from OpenAI and the tokens are paid. Options discussed: an in-memory registry of provider subscriptions per instance
(cancels local streams only) or a cross-instance signal through the database that the streaming attempt polls. Solve
together with "Chat reply generation stops when the user leaves the chat", which moves generation off the SSE
subscriber.

## Chat replies through the OpenAI Responses API (`note-service`)

**Status:** waiting for Spring AI 2.1 GA (deferred 2026-10-16; RC1 of Spring AI 2.1 and Spring Boot 4.2 is due
2026-10-22, GA dates are not announced).

Since the notes search tool (`docs/tasks/2026-10-16-chat-notes-search.md`), chat replies send a function tool, and
OpenAI's `/v1/chat/completions` rejects function tools on gpt-5.6 models unless `reasoning_effort` is `none` (400:
"Function tools with reasoning_effort are not supported ... use /v1/responses"). Spring AI 2.0's `OpenAiChatModel`
supports only Chat Completions, so `note.assistant.reasoning-effort` is `none` for now (it was `low`).

Spring AI 2.1 adds `OpenAiResponsesChatModel` (`spring.ai.openai.chat.api=responses`); `ToolCallingAdvisor` still runs
the tool loop, so `AssistantService` and `NotesSearchTool` stay. It requires Spring Boot 4.2. When both are GA:
- upgrade Spring Boot (all services) and Spring AI, switch to `chat.api=responses`, and set chat replies back to a
  reasoning effort (`low`);
- move the per-call options (`reasoningEffort`, `verbosity`, `promptCacheKey`) to the Responses options in
  `AssistantService`, `NoteSummaryRequestedHandler`, and `NoteSummaryUpdateRequestedHandler`; check that structured
  output (`.entity()` with `useProviderStructuredOutput()`) still works for summaries;
- re-check `ChatTurnExecutionPolicy` and `OutboxLeasePolicy`, which derive leases from `spring.ai.openai.*` timeouts
  and retries, and the usage log (cached tokens) in `AssistantService`;
- not chosen: Spring AI 2.1.0-M1 on Spring Boot 4.2 milestones now, or our own `ChatModel` over `openai-java`'s
  Responses API (throwaway once 2.1 is GA).

## Guard unsaved note edits against in-app navigation (`web`)

**Status:** not implemented. Note edit mode warns on tab close (`beforeunload`) and asks before Cancel, but leaving
through an in-app link (side navigation, another note) drops unsaved edits silently.

react-router's `useBlocker` works only under a data router, and the SPA uses `BrowserRouter`. Moving to
`createBrowserRouter` (route objects, loaders unused) and blocking navigation while `NoteEditForm` is dirty closes the
gap; the same guard would serve the later AI-assisted edit. Recorded from `docs/tasks/2026-10-17-note-manual-edit.md`.


## A login after opening an auth-server page still lands on its 404 (`auth`)

**Status:** not implemented. A login without a saved request now goes to the web app (`defaultSuccessUrl`), but a
browser that first opened a protected auth-server path (`http://auth.uliss.home:9000/` or an unknown one) has that path
saved and returns to it after login, which answers 404 problem+json. A `/` handler on the auth server that redirects to
`app.frontend-url` (and a friendly 404 page for HTML requests) would close it. Recorded from
`docs/tasks/2026-10-17-auth-login-glitches.md`.

## Edit a selected fragment of a note with the model (`note-service`, `web`)

**Status:** not implemented. The note edit command always sends and rewrites the whole text (up to 30,000
characters), so a small change to a long note costs a full rewrite and waits for it.

Sending the selection with surrounding context and replacing only that range in the editor would make edits of long
notes fast and cheaper. Recorded from `docs/tasks/2026-10-17-note-ai-edit.md`.

## HSTS is stripped in the home deployment (`infra`, `web`, `auth`)

**Status:** deliberate for the home deployment (2026-10-18, task `docs/tasks/2026-10-18-home-https.md`); **must be
restored before production**.

Spring Security sends `Strict-Transport-Security` once `auth` sees HTTPS through `X-Forwarded-Proto`; the compose
`web` nginx removes it (`proxy_hide_header`), and `uliss.home` never sends it. With the self-signed local CA, HSTS
would make certificate errors impossible to click through, and it pins the host on every port, which breaks
host-based `bootRun` on `http://auth.uliss.home:9000`. In production (public certificate, edge proxy of ROADMAP
item 11) send HSTS for every public host — `max-age` of at least a year, `includeSubDomains` once all subdomains
serve HTTPS — and drop the `proxy_hide_header`; keep dev hosts out of the production domain.

## Note search and place read the whole note hierarchy

- `NoteHierarchyService.search` and `getPlace` load every note of the user (id, parent, title, age) per call; the
  picker searches after each typing pause. Fine for thousands of notes; at scale, search in SQL (`ILIKE … LIMIT`)
  and read ancestors of the hits with a recursive query. Source: `docs/tasks/2026-10-19-constellations-subnotes.md`.

## Sky performance and stable layout (`web`)

**Status:** deferred from `docs/tasks/2026-10-20-sky.md`. The sky is SVG with a React render per simulation tick and
a synchronous pre-solve of a fresh view: fine for hundreds of stars, slow from about a thousand. Move painting to
Canvas and the layout to a Web Worker when real skies get there. Positions are not kept between visits either, so a
sky can open a little differently after its notes change; cache the last positions per device (next to the sky
settings) if users miss their bearings.

## Deferred dependency migrations

**Status:** deferred 2026-10-21 from the first grouped Dependabot PR; all but Kotlin done in
`docs/tasks/2026-10-21-dependency-majors.md`. Not ignored in `.github/dependabot.yml`: the monthly review reverts it
in the bot branch.

- **Kotlin 2.3 → 2.4, together with Spring Boot 4.2.** Kotlin follows the BOM's `kotlin.version` (`docs/DECISIONS.md`).
  The 2.4 attempt failed every `compileKotlin` with `getPluginClasspaths() is null`, likely because
  `io.spring.dependency-management` forces the BOM's 2.3.21 onto the Build Tools API classpath (not verified). Move
  Kotlin when a stable Boot manages 2.4 (4.2.0-M2 has 2.4.20; Boot 4.1.2 still manages 2.3.21, 2026-11-01). Task `docs/tasks/2026-10-21-kotlin-2-4.md`.

## Jackson pinned over the Spring Boot BOM (`gradle-plugins`)

**Status:** added 2026-10-21. Boot 4.1.1 brought Tomcat 11.0.24 (CRITICAL CVE-2026-65182), Jackson 3.1.5 and Jackson 2
2.21.5 (HIGH), which failed `scan-images`. Boot 4.1.2 manages Tomcat 11.0.27, so its override was dropped
(2026-11-01); its Jackson 3.1.7 and 2.21.7 are still below ours. `io.uliss.kotlin-conventions` overrides the BOM
properties `jackson-bom.version` and `jackson-2-bom.version` from `jackson`, `jackson2` in `gradle/libs.versions.toml`.
Remove both properties and catalog entries with the Boot upgrade that ships these versions or newer; otherwise they
hold back the BOM's later patches. A `check` on the Boot version in the plugin fails the build on any Boot change until
then. Tasks `docs/tasks/2026-10-21-image-security-fixes.md`, `docs/tasks/2026-11-01-dependabot-november.md`.

## Debounced reindex: failure race and large fan-out

- `OutboxService.recordFailure` checks for a newer `PENDING` event with the same `dedup_key` without a lock. A
  `publishDebounced` committing in between makes the retry save hit `uq_outbox_event_pending_dedup_key`; the event
  stays `PROCESSING` until its lease expires and spends one more attempt. Fix: a per-key advisory lock in both paths.
- Renaming, moving or deleting a large constellation branch upserts one event per affected note inside the request
  transaction (and passes all ids to one `in` list). Fine at the current scale; batch the upsert if trees grow large.
- Source: `docs/tasks/2026-10-22-index-place-debounce.md` (code review).

## The place picker loads the whole sky

- The picker's tree and search run on the client from `GET /sky` (every constellation and every note with its place).
  The answer grows with the notes; at thousands of notes, add paging or a lighter notes-tree endpoint.
- `GET /note/notes/search` (the old server-side note search of the picker) has no web caller any more; drop it or reuse
  it when the picker needs server search again.
- Source: `docs/tasks/2026-10-22-picker-tree-notes.md`.

## A chat reply retry races a concurrent Summarize

- `POST /chats/{id}/summarize` takes no chat row lock, while a reply retry checks pending summaries and deletes the
  failed reply under it. A Summarize from another tab in that window either fails its boundary foreign key (500) or,
  if it committed first, loses its `PENDING` request to `ON DELETE CASCADE` and its note ends `FAILED`. Fix: lock the
  chat row in the summary request transaction too.
- Source: `docs/tasks/2026-10-22-chat-turn-detach-retry.md` (code review).

## Focus traps do not see shadow DOM

- `useFocusTrap` finds focusable elements with `querySelectorAll`, which does not reach into shadow roots. In the
  Summarize dialog's "Choose an icon" step (`emoji-picker-element` draws in a shadow root) Tab from the picker's last
  control leaves the card once; the next Tab brings it back, and Shift+Tab from Back cannot reach the picker. Fix:
  walk open shadow roots when collecting focusables, or bring the focus back on a `focusin` outside the trap.
- `NoteIconNormalizer` accepts any well-formed ZWJ sequence of emoji, also one that is not RGI (`😀‍😀`, drawn as two);
  checking against the RGI list would need the emoji data on the server.
- Source: `docs/tasks/2026-10-22-note-icon-emoji.md` (code review).

## Public host names resolve slowly inside containers (`infra`)

Found 2026-10-31 (`docs/tasks/2026-10-31-refresh-timeout-session-loss.md`). Inside the Compose network,
`auth.uliss.home` and `uliss.home` take about 4 s to resolve in the JVM (`InetAddress.getByName`) and 8 s with
`getent`, then answer `127.0.0.1`; service names such as `auth` take under 1 ms. The JVM caches a positive answer for
30 s, so the cost hits the first lookup after a pause. Nothing on a request path resolves these names any more (the
`LoggingAspect` trace that did is fixed), but any future `URL.equals/hashCode`, HTTP call or client to the public
host from a container would stall the same way. Likely an AAAA or upstream query through the Docker Desktop host
resolver timing out; check `docker run --rm --network infra_default <image> getent ahosts auth.uliss.home` and fix in
`infra/docker-compose.yml` (for example `extra_hosts` or a resolver option) without breaking the VPN access path.

## Remove or disable "Summarize again" before the public launch (`note-service`, `web`)

**Status:** deferred; behind the `note-resummarize` feature flag (task `docs/tasks/2026-11-01-note-resummarize.md`).

"Summarize again" exists to test prompt changes on real notes. It replaces the user's edits and additions, so it is not
a product feature yet. Before the public launch either remove it (endpoint, worker, menu item, flag key) or keep the flag
off for everyone and decide whether users get it.

## An admin UI for feature flags (`lib/feature-flags`, `infra`)

**Status:** not needed yet. Flags are edited in `infra/flags/flags.json` on the server.

If flags must change without server access, or by someone else, switch the OpenFeature provider to Unleash (or another
provider with an admin UI) behind the same `Client` calls; the services and the web endpoint stay. The Kubernetes
manifests (not maintained) do not mount the flags file either.

## Show a failed summary update or "Summarize again" to the user (`note-service`, `web`)

**Status:** deferred. Both end their request as `FAILED`, keep the old text and only log the failure; the note just stops
showing "Updating this note…", so the user cannot tell a failure from a result that changed nothing.

Expose the last request's outcome on the note (or in its status stream) and show a short notice with a retry.

## User profile: a note is re-read after a rename or an icon change (`note-service`)

**Status:** accepted for now (2026-11-02, `docs/tasks/2026-11-02-user-profile.md`).

The profile reads notes after its `(updated_at, id)` mark, and JPA auditing moves `updated_at` on every save, so a
rename or an icon change sends the unchanged note to the next profile update. The cost is one extra note in a batch and
a profile rewrite that should change little. If it shows in practice, add a `content_updated_at` column that only text
changes move and read the profile by it.

## User profile: a batch the model always fails on stops the profile (`note-service`)

**Status:** completed 2026-11-03 (`docs/tasks/2026-11-02-user-profile-rebuild.md`): a batch that fails for good is
halved an hour later, and a single failing note is skipped past the mark with an `error` log naming it.

A batch the provider refuses for its content, or answers with blank text every time, fails its event after
`note.outbox.max-attempts`; the mark does not move, so every night queues the same batch again and the profile never
moves on. Nothing tells the user. Options: treat a content refusal as non-retryable and skip the batch past the mark
(its notes never reach the profile), or skip one note after N failed nights. A terminal-failure `error` log naming the
user and the mark is part of finding these cases.

## User profile: a rebuild started during a retried refresh inherits its attempts (`note-service`)

**Status:** accepted for now (2026-11-03, `docs/tasks/2026-11-02-user-profile-rebuild.md`).

`POST /note/profile/rebuild` moves the user's PENDING refresh event to now through `upsertPendingByDedupKey`, and the
event keeps the attempts it spent on a live batch. If the rebuild's first batch then fails on the last attempt,
`handleFailedBatch` halves the draft's batch (or, at a shrink above zero, skips its lone note) although that batch
failed once. Rare and bounded: one extra halving with an hour's delay, at worst one note missing from the rebuilt
profile until the next rebuild. Fix options: reset `attempts` when a PENDING event is moved to new work, or record in
the payload which mode (update or a rebuild id) the attempts belong to and act only on a match. The terminal-failure
log also prints the live profile's mark while a rebuild runs.


## Pins: an unpinned row disappears until its list page refetches (`web`)

**Status:** accepted for now (2026-11-04, `docs/tasks/2026-11-03-pin-chats-notes.md`).

An unpin fires one list-change event, which refetches the shared pinned list (`ui/pins/pinned.ts`) and the keyset page
separately. When the pinned list answers first, the row leaves the Pinned group while the page still shown was fetched
without it, so on a slow network the row is gone for a moment from the side nav and `/chats` / `/notes`. A pin does not
have this (`addPinned` shows it at once, `withoutPinned` hides the page copy). Fix options: hold a just unpinned item in
the page until its next result lands, or refetch the pinned list only after the page refetch has been applied.
Smaller related gaps: with the pinned list failed, the row menu on a chat or note screen shows Pin disabled without a
reason, and the side nav says "Your chats and notes did not load" when only a pinned list failed.

## Emoji search is English-only (`uliss-design-system`, `web`)

- `EmojiPicker` translates the library's own labels (categories, search label, skin tones) but its data and search
  stay English: the app serves `emoji-picker-element-data/en/...` and both `Database` and `Picker` use `locale: 'en'`,
  so a Russian query («кот») finds nothing. Russian search needs the `ru` data file served next to the English one, a
  `locale`-aware `dataSource`, and a separate IndexedDB store per locale (favorites would not carry over). Agreed with
  the user to defer (task `docs/tasks/2026-11-04-russian-localization.md`).

## Note posters are cached only by the browser's HTTP cache (`web`)

- A poster is a third-party https image (task `docs/tasks/2026-11-09-note-poster.md`); how long the browser keeps it is
  up to the image's host (`Cache-Control`, else heuristics). A Service Worker with the Cache API could guarantee it, but
  third-party images without CORS are opaque responses that Chrome counts as about 7 MB of quota each, so a sky full of
  avatars would evict itself. Agreed with the user to wait for posters on our own storage (S3), where we set the cache
  headers ourselves.

## Flaky panel specs in the Playwright container (`web`)

- `sub-notes.spec.ts` and `note-places.spec.ts` fail 1–2 of 10 tests per run on the base commit `4bed268` too
  (checked three times on a clean `git archive`, 2026-11-09): a click or fill on the place picker times out after
  "element was detached from the DOM", or an earlier screen's element is not found. Seen on Apple Silicon, where the
  container runs as `linux/amd64` under emulation; `visual.spec.ts` screenshots of `chat · desktop` and
  `reduced-motion` failed once and passed on the next run. Find what re-renders the place picker after a move, or wait
  for the panel to settle in those specs, before the next panel task (found in `docs/tasks/2026-11-09-note-poster.md`).

## A poster save racing the note's deletion answers 500 (`note`)

- `NotePosterStore.save` inserts `INSERT … SELECT … FROM note.notes WHERE id AND user_id ON CONFLICT DO UPDATE`
  (task `docs/tasks/2026-11-10-note-poster-crop.md`). If the note is deleted and committed between that `SELECT` and
  the insert, the foreign key fails and the `DataIntegrityViolationException` surfaces as 500 instead of 404. Needs a
  delete and a `PUT …/poster` of the same note at the same moment; map the violation to "not found" in the store when
  it is seen in practice (found by the code review).

## Schema snapshots for `auth` and `user` (`auth`, `user`)

- `note` has a generated `SCHEMA.md` checked by `NoteSchemaSnapshotIntegrationTest` (task
  `docs/tasks/2026-11-10-note-schema-snapshot.md`); `auth` (schema `auth`) and `user` (schema `profile`) have none yet.
  When their migrations grow, move the generator (`NoteSchemaReader`, `SchemaDumpNormalizer`, `SchemaSnapshotRenderer`,
  `SchemaCoverage`) into the `:database` test fixtures with the schema name as a parameter, and give each service a
  section map, a test and an `updateSchemaSnapshot` task.

## A summary with nothing of the user's hangs for minutes, then fails silently (`note`, `web`)

- When the chat part to summarize holds no thought of the user's (seen 2026-11-13: a pasted Wikipedia passage named
  «Робби Уильямс», task `docs/tasks/2026-11-12-summary-new-note.md`), the model returns a blank main thought.
  `NoteBodyDraft.toNoteContent` throws an `IllegalStateException`, the outbox retries the same cached prompt three
  times with backoff, and the note shows "generating" for minutes before it turns `FAILED` with no explanation. Same
  for a first summary the user named. Treat a blank draft as final at once (non-retryable failure), and tell the user
  that nothing in the new messages could be saved, instead of a silent `FAILED`.

## Material the user brings into a chat is dropped from notes (`note`)

- `USER_THOUGHT_RULES` in `ChatPrompts` keeps only the user's own statements, so a passage the user pasted and chose
  to summarize is lost. Agreed direction (2026-11-13): Uliss is a diary, nothing the user brought and did not discard
  is lost, and nothing borrowed becomes the user's view. The user's own thoughts lead; brought material is kept short
  and marked as kept, not authored ("you saved a passage about …"), only as far as it explains those thoughts, and
  makes up the note when there are none. A passage pasted only to ask about it stays out when the user's conclusion
  covers it. Touches the create, update and branch prompts and the user profile, which must not read kept material
  as the user's views. Design and check it on real chats (the «Робби Уильямс» chat is one) before changing prompts.

## A main note at the 100 000-character limit keeps its chat blocked (`note`, `web`)

- A Summarize chain step (and a plain Update) that would push the note past `NoteContentNormalizer.MAX_CHARS` fails
  as `FAILED`; the chain stops and note-service logs WARN `summary chunk does not fit the note limit`. A chat whose
  tail is past `note.assistant.tail.hard-chars` then stays blocked: every new Summarize fails the same way, and the UI
  does not say why. The only way out is to shorten or delete the note by hand. Accepted as rare (hundreds of pages of
  notes, task `docs/tasks/2026-11-17-chat-tail-limit.md`, 2026-11-18). Options when it matters: start a new main note
  from the chunk that does not fit, or tell the user in the banner.
