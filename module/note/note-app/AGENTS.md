# Note service instructions

Read the repository `AGENTS.md`, this module's `README.md`, and the security-library guidance before editing
note-service.

## Invariants

- The service owns persistent chats, asynchronous summaries, notes, and the note/RAG schema.
- The model never chooses whose notes a tool reads: tools receive the user from the server, not from tool arguments.
- Every chat read/write must enforce ownership with the authenticated user identifier. A chat owned by someone else
  remains indistinguishable from a missing chat.
- Persist the user message before requesting an assistant response. Persist a terminal `FAILED` assistant message when
  a turn fails before producing content.
- Streaming must derive `COMPLETE`, `PARTIAL`, or `FAILED` from the terminal signal and buffered content, and run
  blocking JPA persistence off the reactive event-loop thread.
- Preserve the SSE contract (`activity`, `append`, `pending`, `done`, `error`, and `title` in a new chat's first
  turn) and the `/note` prefix supplied by `uliss.web.path-prefix` (`WebMvcPathPrefixConfig` in `:security`).
- Keep `ChatClientConfig` provider-neutral. Provider selection and model properties belong in configuration.
  Per-purpose OpenAI options (`reasoningEffort`, `verbosity`) are passed per call in `AssistantService`,
  `NoteSummaryRequestedHandler`, `NoteSummaryUpdateRequestedHandler`, `NoteSummaryBranchRequestedHandler`,
  `NoteResummarizeRequestedHandler`,
  `NoteAiEditService`, `UserProfileRefreshRequestedHandler`, and `ChatTitleService`, with values from
  `note.assistant` / `note.summary` / `note.ai-edit` / `note.profile` / `note.chat-title` properties.

## Implementation rules

- Keep controller code limited to transport and authentication mapping; conversation orchestration belongs in services.
- Services in different domains (chat, note) never call each other or each other's repositories; a facade composes
  them. Within one domain a service may use a lower-level service (e.g. `AssistantService` → `ChatTurnService`).
- Changes to SSE events, message status, ownership lookup, or chat DTOs are frontend contract changes and require
  synchronized web tests/changes.
- Flyway migrations are append-only. Add a new versioned migration for every schema change; never edit an existing
  migration. Preserve the service-owned `note` schema and pgvector compatibility.
- After a schema change run `./gradlew :note:updateSchemaSnapshot` and commit the regenerated `SCHEMA.md` with the
  migration; a new table first needs a section in `NoteSchemaSections` (test code).
- Message pagination is limited to the existing browser-history contract.
- Initial chat creation and first-turn reservation happen in one transaction, deriving the first-message title there.
  The frontend must not generate chat IDs or titles. A newly created chat (not a replayed key) is then named by one
  `ChatTitleService` call after commit, stored only over a `FIRST_MESSAGE` title, never over a user's rename; it must
  never fail or delay the reply's `done`/`error`.
- A `CHAT_SUMMARY` note title comes from the user (`SummarizeRequest.title`, then the call asks for a `NoteBodyDraft`)
  or from the same structured-output call as its content (`NoteDraft`); never add a second provider call for it. Keep
  per-field output rules in the draft schema descriptions, not the system prompt.
- Persist the initial request key so a retry can recover the backend-generated chat after response loss.

## Package layout

Folders are organized by architectural role, not by domain — `chat` and `note` classes stay mixed
within each role folder; split a role folder by domain only if it actually becomes hard to navigate,
never preemptively (a `graph` domain is planned but doesn't exist yet).

- `model/` — JPA `@Entity` + enums only. `model/payload/` — JSON blobs living inside another
  entity's column (not their own table). `model/projection/` — read-only row shapes that are not
  Hibernate-managed entities: mapped via raw `JdbcTemplate` (e.g. `ChatTurn`) or a JPQL constructor
  projection (e.g. `ChatNoteCount`).
- `*Properties` (raw `@ConfigurationProperties`) live next to their sole consumer, never in a shared
  `properties/` folder. `policy/` holds classes that derive a value from properties plus other
  independent config sources (e.g. a computed lease `Duration`) — properties bind 1:1 from config,
  policies compute something no config key sets directly.
- `outbox/` root is the generic engine's contract (`OutboxService`, `OutboxEventType`,
  `OutboxHandler`/`OutboxTerminalFailureHandler`, `OutboxProperties`); `outbox/infra/` is wiring
  nothing outside `outbox/` calls directly (`OutboxPoller`, `OutboxEventProcessor`). Handler
  implementations (e.g. `NoteSummaryRequestedHandler`) are business logic, not engine code — they
  live in `service/handler/`.
- `service/` root is real `@Service` orchestrators; `facade/` coordinates several services per
  controller use case; `handler/` implements an outbox entry-point interface; `output/` is a
  non-service, non-DTO return shape (e.g. `AssistantReplyStream` wraps a live `Flux`, so it can't be
  a DTO — a DTO is a materialized value, not a handle to unfinished work); `tool/` holds model-callable tools
  (`@Tool` classes built per request, not beans) and their contracts.
- `dto/request/` and `dto/response/` are the HTTP wire boundary — never leak a raw entity into
  either. `dto/internal/` is for result types that cross service → facade → controller but never
  HTTP.

## Verification

- Only the user may launch live `:note:promptEval` manually. Agents must never launch a live evaluation, including
  for verification, retries, or baselines. Keep prompt evaluation and its harness checks out of ordinary unit and
  integration tests, regular builds, CI, and automation.
- For a change that can affect generated chat replies or new summaries, request the user's manual evaluation of the
  base and candidate revisions. This includes changes to prompts, generation settings, models, API, input context,
  tools, and schemas. Follow [Prompt evaluation](README.md#prompt-evaluation) and compare saved results with the same
  corpus, rubric, and judge. For a model change that also changes the judge, review the reports separately.
- Review scores by criterion and read the responses where quality drops or the repeats disagree. Record the run IDs,
  comparison outcome, and any incomplete verification in the PR. Link the PR in the local evaluation history. The
  full reports and model output stay local.
- Use `./gradlew :note:test` for controller and service behavior.
- Use `./gradlew :note:integrationTest` for persistence, migration, AI wiring, or streaming integration changes; Docker
  is required.
- Do not run `:note:bootRun`, call the external AI provider, or write to the database without explicit permission.
