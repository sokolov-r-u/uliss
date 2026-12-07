# Architecture decisions: note-service

Append-only log of architecture decisions. Newest at the end; a reversed decision gets a new entry that names the
one it replaces. Format: see the repository `AGENTS.md` ("Architecture decisions").

## 2026-10-14 — Outbox claims are fenced by a lease id

- **Decision:** every claim counts as an attempt and issues a new `leaseId`; `complete`/`recordFailure` apply only
  while the lease still matches. An expired claim that used the last attempt is failed (with its terminal handler)
  instead of being handed out again. Leases derive from the OpenAI SDK settings (`spring.ai.openai.*`).
- **Consequences:** domain writes made by a handler are not fenced; a handler must check the domain state itself.
- **Source:** commits `0903875`, `5cb5ec4`.

## 2026-10-15 — An instance claims only event types it can handle

- **Context:** with attempts counted per claim, an instance without a handler for a type (rolling deploy) burned the
  attempts of that type's events until they failed.
- **Decision:** `OutboxService.claim()` filters by the types of the registered `OutboxHandler`s (injected with
  `@Lazy` to break the OutboxService → service → handler → OutboxService cycle).
- **Source:** commit `578468f`.

## 2026-10-15 — Assistant replies without text are not history

- **Decision:** one predicate, `ChatMessageEntity.isEmptyAssistantReply()` (assistant role, blank content), removes
  such replies from the provider chat history and from the summary retrieval query. The summary prompt itself still
  sees every message with its status.
- **Source:** commits `f1de74d`, `55da254`.

## 2026-10-14 — The note status stream is bounded

- **Decision:** the stream sends SSE comment heartbeats and closes after 10 minutes; the SPA re-reads the note and
  reconnects while it is generating (`module/web/DECISIONS.md`).
- **Source:** commits `bbfc872`, `77a398b`.

## 2026-10-15 — A summary that outlives its lease is dropped

- **Context:** the outbox fails a note when the last attempt's lease expires, while that worker may still be waiting
  for the provider (the OpenAI SDK honours any server `Retry-After` without an upper bound). Accepting the late
  result (commit `d57c929`) produced duplicate notes when the user had already requested a new summary.
- **Decision:** replaces "accept a late chat summary for a failed note" (`d57c929`, `6b5cba8`): late is late.
  `completeChatSummary` saves only into a GENERATING note. To keep the wait short, the summary lease is bounded to
  6 minutes (chat `max-retries: 2`, embedding `timeout: 30s` → ≈ 5.2 min), checked by a test of the shipped
  `application.yaml`.
- **Consequences:** a slow summary costs its tokens and ends FAILED; the user requests a new one. Chat turns get one
  provider retry less; embedding calls (indexing, RAG search) time out after 30 s. A worker past its lease is not
  interrupted (`docs/TECH_DEBT.md`).
- **Source:** `docs/tasks/2026-10-15-review-fixes.md`.


## 2026-10-15 — Summarize requests carry a status; one in flight per chat

- **Context:** a later Summarize appends to the chat's existing note, so one note gets many requests and the note
  status no longer describes a request.
- **Decision:** `summary_request.status` (`PENDING`, `APPLIED`, `NOTHING_NEW`, `FAILED`) replaces the unique
  `note_id`. A partial unique index allows one `PENDING` request per chat; a second one is 409
  `SUMMARY_IN_PROGRESS`. `chat_note.summarized_through_message_id` is the durable boundary of what a note covers;
  deleting the boundary message nulls it (the whole chat counts as unsummarized) instead of dropping the link.
- **Consequences:** `summary_request` stays short-lived idempotency and in-flight state; nothing durable reads it.
- **Source:** `docs/tasks/2026-10-08-summary-update.md`.

## 2026-10-15 — A later Summarize appends a dated addendum to the current note

- **Decision:** the current note is the chat's latest `READY` `CHAT_SUMMARY` note. `UPDATE` reads only the messages
  after its boundary, embeds only them for RAG and excludes the note itself from the search, and gets a
  `NoteAddendumDraft` (no title). The backend, not the model, appends `---` and a `## yyyy-MM-dd` (UTC) heading.
  `applyChatSummaryUpdate` first moves the request out of `PENDING` with a conditional update, so a redelivered or
  late event never appends twice; a concurrent rename fails the transaction on the note version and the outbox
  retries. Creating a second note from the same chat is deferred (`docs/TECH_DEBT.md`).
- **Consequences:** the latest message page carries `summary`; the SPA hides Summarize when the latest message is the
  boundary. `NOTHING_NEW` and `FAILED` outcomes are not shown to the user yet.
- **Source:** `docs/tasks/2026-10-08-summary-update.md`.

## 2026-10-16 — Outbox retries are jittered

- **Context:** events that fail together (a provider outage) were all rescheduled to the same moment and retried as one
  burst.
- **Decision:** `OutboxBackoff` keeps the 30 s doubling step capped at 30 min and spreads each delay by ±20%; the cap
  stays a hard upper bound.
- **Source:** `docs/tasks/2026-10-16-code-quality-cleanup.md`.

## 2026-10-16 — A running summary update is visible on the note

- **Context:** a note stays `READY` while its update runs, so an opened note page showed the old content and never
  learned about the addendum.
- **Decision:** note and status responses carry `updating`: the note is `READY` and has a `PENDING` summary request.
  The status stream treats `READY` as terminal only when `updating` is false; the request state stays in
  `summary_request`, no new note status.
- **Source:** `docs/tasks/2026-10-16-note-update-live-refresh.md`.

## 2026-10-16 — Full model exchanges are logged at DEBUG

- **Context:** prompts are still being tuned, but the logs held only the user's text, truncated by call tracing; the
  assembled request (system prompt, history, RAG chunks) and the raw response were never logged.
- **Decision:** the shared `ChatClient` gets Spring AI's `SimpleLoggerAdvisor` as a default advisor; its logger level
  is `LOG_LEVEL_AI` (default `info`). Requests and responses are logged whole, user content included.
- **Consequences:** at DEBUG every chat turn and summary writes its full context to the log; keep `info` in
  production.
- **Source:** task `docs/tasks/2026-10-16-log-cleanup.md`.

## 2026-10-16 — The chat model searches the user's notes through a tool

- **Context:** chat replies did not know the user's notes; RAG was used only by Summarize.
- **Decision:** the model gets a per-turn `searchNotes(query)` tool (OpenAI function calling through Spring AI's
  `ToolCallingAdvisor`) instead of a search before every message, so it searches only when needed and writes its own
  query. `ChatFacade` passes `AssistantService` a `NoteSearch` bound to the user that leaves out the chat's current
  summary note, so the chat domain does not call note services. Limits: top-5, similarity 0.70, 3 searches per turn.
  A failed search is returned to the model as text. Each search extends the attempt's lease to `now + lease`
  (fenced by attempt, never shortened) instead of a lease sized for the worst case of every search, which would make a
  retry after a crash wait about 20 minutes. Search progress is the new SSE event `activity`
  (`SEARCHING_NOTES` / `THINKING`), not persisted and not replayed.
- **Consequences:** a turn makes one more model call per search; found fragments are not in the saved history, so a
  later turn searches again. OpenAI's hosted `file_search` is not used: notes stay in our pgvector.
- **Source:** task `docs/tasks/2026-10-16-chat-notes-search.md`.

## 2026-10-16 — The notes search tool bounds the tool-calling loop

- **Context:** refines "The chat model searches the user's notes through a tool": the 3-search limit only refused
  searches, while Spring AI's `ToolCallingAdvisor` has no iteration cap, so a model that kept calling the tool kept
  making paid model calls.
- **Decision:** every call counts (blank queries too); the first call over the limit is refused with text, the next one
  throws `NotesSearchAbortedException`, which ends the turn. It is a checked exception on purpose: Spring AI returns
  runtime tool failures to the model but rethrows other causes. A search whose lease extension reports a lost fence ends
  the turn the same way; a lease-extension error is reported to the model as "search unavailable".
- **Consequences:** a turn makes at most `max-calls-per-turn + 2` model calls; an aborted turn ends `FAILED` or
  `PARTIAL` like a provider error.
- **Source:** task `docs/tasks/2026-10-16-chat-notes-search.md` (code review).

## 2026-10-16 — Chat replies run without reasoning until the Responses API

- **Context:** with the `searchNotes` tool, gpt-5.6 on `/v1/chat/completions` answers 400 unless `reasoning_effort` is
  `none`; Spring AI 2.0 has no Responses API model.
- **Decision:** `note.assistant.reasoning-effort` is `none` (was `low`); summaries keep `medium`, since they send no
  tools. Moving chat replies to `OpenAiResponsesChatModel` waits for Spring AI 2.1 GA (`docs/TECH_DEBT.md`).
- **Source:** task `docs/tasks/2026-10-16-chat-notes-search.md`.

## 2026-10-16 — RAG similarity thresholds measured on real notes

- **Context:** every RAG search returned nothing, in chat and in Summarize: `min-similarity` was 0.70 for both. With
  `text-embedding-3-small`, pairwise cosine similarity of one user's 12 indexed notes measured 0.46-0.69 for notes on
  the same topic (music) and 0.27-0.45 across topics (music vs. anime and film); no pair reached 0.70.
- **Decision:** Summarize (`note.summary.retrieval-min-similarity`) uses 0.50: its query is a transcript, so it compares
  like note-to-note text. The chat notes search (`note.assistant.notes-search.min-similarity`) uses 0.30: a short query
  scores lower than a note, so the floor only drops unrelated text and top-5 plus the model choose what is relevant.
- **Consequences:** the sample is small and mostly one topic; re-measure when users have more and more varied notes.
- **Source:** task `docs/tasks/2026-10-16-chat-notes-search.md` (manual test: 0 chunks for a Bowie query while a
  Bowie note was indexed).

## 2026-10-16 — Summaries keep every thought worth remembering

- **Context:** a note allowed at most three secondary thoughts ("fewer is better", and the backend dropped the rest).
  Re-summarizing a long chat about two albums kept only the final comparison and lost several of the user's distinct
  views.
- **Decision:** no fixed limit on secondary thoughts, for new notes and addenda; nothing is dropped in code. The main
  thought is the line the whole chat followed; a secondary thought must still matter without the chat (a distinct
  opinion, conclusion, preference, decision, or intention), not a passing remark or a detail of the main thought.
- **Consequences:** notes from long chats get longer; the "would still matter without this chat" filter is what keeps
  them from becoming a per-message retelling.
- **Source:** task `docs/tasks/2026-10-16-chat-notes-search.md` (manual test of a re-summarized Bowie chat).

## 2026-10-17 — Versioned full-note edits

- **Context:** users edit a note's title and Markdown content by hand; a repeated Summarize appends to the same note
  and another tab may save in between.
- **Decision:** `PUT /note/notes/{noteId}` replaces title and content and carries the `@Version` value the edit
  started from (`NoteResponse.version`). A mismatch, or a concurrent commit caught on flush, is
  `409 NOTE_VERSION_CONFLICT`; an edit is refused with `409 NOTE_UPDATING` while a summary update is pending, because
  that update was drafted from the content the edit replaces. Content is capped at 100,000 characters. A summary
  update applied after an edit appends to the edited content.
- **Source:** task `docs/tasks/2026-10-17-note-manual-edit.md`, block 1.

## 2026-10-17 — Chat activity is `chat.updated_at`

- **Context:** chat lists must show the most recently active chat first; `updated_at` changed only on rename, and the
  server ordered by `created_at`.
- **Decision:** `chat.updated_at` is the chat's last activity. A rename (JPA last-modified date), a new user message
  (in the turn-reservation transaction) and a new Summarize request (create or update) set it; replays of the same
  idempotency key do not. `touchActivity` leaves `version` alone so concurrent JPA writes are not rejected.
  `GET /note/chats` orders by `updated_at DESC, id DESC` (index `idx_chat_user_id_updated_at`); V10 backfills it from
  the latest message.
- **Source:** task `docs/tasks/2026-10-17-chat-activity-order.md`, block 1.

## 2026-10-17 — Model rewrites of a note are streamed drafts

- **Context:** task 2 of the note-editing epic: the user edits a note with a typed command to the model; the result
  must be reviewable and revertible before anything is stored.
- **Decision:** `POST /note/notes/{noteId}/ai-edit` takes the command and the text as the editor holds it (unsaved
  edits included), checks only that the note is the user's, `READY` and not updating, and streams the model's
  Markdown as SSE `append` → `done` / `error`. Nothing is persisted and no outbox is used: the user waits for the
  result, and saving stays the versioned `PUT`. Plain streamed text, not structured output, so tokens can be shown as
  they come; the system prompt asks for the whole note only and marks the note text as data. The model gets no RAG,
  history or tools, and never the title. Limits: command 1–1,000 and text 1–30,000 characters. Options
  `note.ai-edit`: reasoning `low`, verbosity `medium` (low verbosity invites shortening the note).
- **Consequences:** a version conflict surfaces only on Save; the model may still add a preface or a code fence,
  which the prompt alone guards against.
- **Source:** task `docs/tasks/2026-10-17-note-ai-edit.md`, block 1.

## 2026-10-17 — Dictation is transcribed through note-service

- **Context:** voice input in every chat composer (chat, new chat, note edit command); the key and the per-user
  control must stay on the server.
- **Decision:** the browser records one file and posts it to `POST /note/speech/transcriptions`; note-service checks
  the declared type against a whitelist and the container signature (WebM, Ogg, MP4), the size against
  `note.speech.max-file-size`, and calls Spring AI's auto-configured `OpenAiAudioTranscriptionModel`
  (`gpt-4o-transcribe`), naming the file by its container so the provider picks the decoder. The recording length is
  a config value (`note.speech.max-duration`, 5 minutes) that the browser reads from `GET /note/speech/settings` and
  enforces; the server never decodes, stores or logs audio. No language is passed. A provider failure is
  `502 TRANSCRIPTION_FAILED` with no server retry: the user retries the kept recording.
- **Consequences:** the server limits only bytes, not seconds; truncation of long files by `gpt-4o-transcribe` is
  checked by hand and answered by lowering the config value. The multipart limit (11 MB) is a backstop above the
  service limit, and nginx allows 12 MB bodies under `/note/`.
- **Source:** task `docs/tasks/2026-10-17-voice-input.md`, block 1.

## 2026-10-18 — Constellations are their own tree table; the epic's schema lands at once

- **Context:** the constellations epic needs a tree of places, multi-membership of notes with one main, and sub-notes.
- **Decision:** V11 creates `note.constellations` (a tree via `parent_id`), `note.note_constellation` and
  `notes.parent_note_id` together; the last two are unused until later tasks. Constellations are not notes with a
  type: notes carry status, versions, RAG, outbox and chats that a shared table would have to filter everywhere.
  Composite FKs on `(id, user_id)` keep parents and memberships within one user. A root stores `hue` (0–359) and no
  `lightness`; a sub-constellation stores a `lightness` step (`DEEP`, `BASE`, `LIGHT`, `PALE`) and inherits the root's
  hue; a `CHECK` on `parent_id IS NULL` enforces it. Names are unique regardless of case among roots and among
  siblings through one unique index `(user_id, parent_id, lower(name)) NULLS NOT DISTINCT`. Memberships cascade with
  the note but not with the constellation: the service moves or drops them. A branch is deleted with a recursive CTE.
- **Consequences:** existing notes stay without a place; nothing is backfilled.
- **Source:** task `docs/tasks/2026-10-18-constellations-tree.md`, block 1.

## 2026-10-18 — Constellation tree rules live in `ConstellationService` under a per-user lock

- **Decision:** names are trimmed with whitespace runs collapsed, 1–40 code points. A new root takes the palette tone
  least used by the user's roots (earliest on a tie); a new sub-constellation is `LIGHT` right under a root and `PALE`
  deeper. A root moved under another node drops its hue and takes the default lightness of its new depth; a
  sub-constellation made a root keeps the hue it inherited; other moves keep the lightness. A move into the own branch
  is `409 CONSTELLATION_MOVE_CYCLE`, a taken name `409 CONSTELLATION_NAME_TAKEN`. Every change takes a transactional
  advisory lock on the user (`pg_advisory_xact_lock`) and checks against a fresh snapshot of the whole tree: two
  moves checked separately could close a cycle that the schema cannot see.
- **Consequences:** one user's tree changes are serialized; reads take no lock. The tree is loaded whole per change,
  which assumes trees of hundreds of nodes, not millions.
- **Source:** task `docs/tasks/2026-10-18-constellations-tree.md`, block 2.

## 2026-10-19 — Note memberships are replaced as a whole set by pure placement rules

- **Context:** task 2 of the constellations epic puts notes into constellations: one main among several memberships.
- **Decision:** `NotePlacement` holds the rules as pure functions over one note's memberships: the first constellation
  becomes main, a removed main promotes the oldest remaining membership (earliest `added_at`, then the smallest id), a
  deleted branch drops its memberships and moves a note that had no other place to the chosen target as main.
  `NoteConstellationStore` (`JdbcTemplate`) writes a changed note by deleting all its rows and inserting the new set:
  JPA would flush the new main's update before the old main's delete and trip the one-main partial index. Tree counts
  come from one recursive query: distinct notes per subtree and per node itself.
- **Source:** task `docs/tasks/2026-10-19-constellations-notes.md`, block 1.

## 2026-10-19 — Note places change under the tree lock; deleting a branch moves only notes that need it

- **Decision:** `NotePlacementService` adds, removes and promotes memberships under the same per-user advisory lock as
  tree changes, so a membership cannot race the deletion of its branch and two first additions cannot both become
  main. A note with `parent_note_id` refuses memberships (`409 NOTE_PLACE_INHERITED`). Any note status may be placed.
  `ConstellationService.delete` takes an optional target: in one transaction it drops the branch's memberships
  (promoting a main where one was lost), moves notes placed only inside the branch to the target as main (or leaves them
  without a place), and deletes the branch. The target must be the user's and outside the branch (`404` / `400`).
  `getDeletionImpact` counts the notes that need the move.
- **Source:** task `docs/tasks/2026-10-19-constellations-notes.md`, block 2.

## 2026-10-19 — A note has one place per line of the tree

- **Context:** after the manual test of task 2 the user wants a note in Jazz or in Music, never in both, while Jazz and
  Rock side by side stay allowed.
- **Decision:** `NotePlacement` takes the tree's `isAncestor` relation. Adding or promoting a constellation replaces
  the note's places on the same line, keeping their main flag. A branch move runs `keepDeepest` over the notes of the
  moved branch: the ancestor place goes, a lost main passes to the oldest remaining descendant place. The checks use
  the tree snapshot already loaded under the lock. `V12` applies the same rule once to existing memberships.
- **Source:** task `docs/tasks/2026-10-19-constellations-notes.md`, block 5.

## 2026-10-19 — A summary note is placed together with its summarize request

- **Context:** task 3 of the constellations epic lets the user pick the constellation of a chat's first summary note
  before generation, which runs asynchronously through the outbox.
- **Decision:** `SummarizeRequest.constellationId` (CREATE only, `400` with UPDATE) is applied by
  `NoteService.requestChatSummary` through `NotePlacementService.add`, in the transaction that creates the `GENERATING`
  note, its `summary_request` and the outbox event. The choice is not carried in the payload or applied on `READY`: the
  user, not the model, chose the place, the note shows in the branch at once, and branch deletion already handles
  memberships of notes in any status. A failed generation keeps its place; the next Summarize is CREATE again. A
  replayed key returns the original note before any check and never changes its place, also when a concurrent
  duplicate loses the reservation. A missing or foreign constellation rolls the whole request back with
  `404 CONSTELLATION_NOT_FOUND`, now the code of every placement change, so the client tells it from a missing chat.
- **Source:** task `docs/tasks/2026-10-19-constellations-summarize.md`, block 1.

## 2026-10-19 — Sub-notes live where their top note lives; the hierarchy is read whole

- **Context:** task 4 of the constellations epic nests notes under notes at any depth (`notes.parent_note_id` from
  V11); a sub-note has no memberships of its own.
- **Decision:** `NoteHierarchy` holds the rules as pure functions over a snapshot of the user's notes (id, parent,
  title, age) that `NoteHierarchyStore` reads in one query: ancestors, subtree, the top note whose place a sub-note
  inherits, the cycle check (a note never moves under itself or its descendant) and the title search for the picker.
  Tree counts treat a sub-note as placed wherever its top note is placed (a recursive CTE with `UNION`, so even
  corrupted cyclic data terminates); `ownNoteCount` includes the sub-notes of the node's own notes. "Notes here" and
  "Without constellation" return the place's notes with all their descendants, and `NoteResponse.parentNoteId` lets
  the client nest them. A subtree is deleted in one statement, so the parent FK (no cascade) is checked at its end.
- **Consequences:** like the constellation tree, the hierarchy is loaded whole per change or search, which assumes
  thousands of notes per user, not millions.
- **Source:** task `docs/tasks/2026-10-19-constellations-subnotes.md`, block 1.

## 2026-10-19 — Moving notes under notes, and deleting a parent with a choice

- **Decision:** `NoteHierarchyService` changes parent links under the user's tree lock, the same lock as
  constellations and memberships, against a fresh snapshot: two opposite moves cannot close a cycle and a parent
  cannot be deleted under a new sub-note. `PUT /notes/{id}/parent` drops the note's own memberships;
  `DELETE /notes/{id}/parent?moveTo=` ("Move out") makes `moveTo` the only, main place or leaves the note without one,
  and does nothing for a top note, so a retry is harmless. A cycle is `409 NOTE_MOVE_CYCLE`; a missing parent is
  `404 PARENT_NOTE_NOT_FOUND`, a code of its own so the client tells it from the missing note. Summarize takes
  `parentNoteId` as an alternative to `constellationId` (both: `400`) and hangs the `GENERATING` note in the request's
  transaction, like a constellation. Deleting a note with sub-notes needs `?subNotes=KEEP|DELETE`; without it
  `409 NOTE_HAS_SUB_NOTES`, so a sub-note created after the dialog opened is never lost silently. `KEEP` moves the
  direct sub-notes to the note's parent, or makes them top notes with a copy of its memberships with their joining
  times, so later promotions follow the same order (`NoteRemoval.keepSubNotes`). `DELETE` removes the whole subtree in
  one statement; FK cascades take chat links, summary requests, memberships and RAG chunks, and chats stay.
- **Consequences:** deleting a note moved from `NoteService` to `NoteHierarchyService`. The picker's note search is
  server-side over the same snapshot (up to 20 hits, prefix matches first), each hit with its path.
- **Source:** task `docs/tasks/2026-10-19-constellations-subnotes.md`, block 2.

## 2026-10-20 — The sky is one snapshot

- **Context:** the Sky screen draws the whole constellation tree and every note at once; reading them through the
  existing endpoints would take a request per constellation and could mix two moments.
- **Decision:** `GET /sky` returns the tree and the stars in one read-only `REPEATABLE_READ` transaction. `SkyStore`
  reads all notes of the user (no text) and all memberships in two queries; `SkyNotes` decides the stars as a pure
  function: only `READY` titled notes are stars, a star hangs under its nearest star ancestor, and a star with no star
  above it carries its top note's memberships, so a note being written never hides its sub-notes or their place.
- **Consequences:** the client builds the sky without further requests and fetches a note's text only when a star is
  opened. Like the trees, the snapshot is loaded whole, which assumes thousands of notes per user.
- **Source:** task `docs/tasks/2026-10-20-sky.md`, block 1.

## 2026-10-21 — An abandoned turn does not block its chat; chat streams send heartbeats

- **Context:** a turn whose lease expired (the service restarted mid-stream) could be resumed or failed only by a
  request with its own idempotency key. A client that had lost the key got 409 for every new message until the chat
  was deleted. The chat reply stream had no heartbeat, unlike ai-edit and status streams.
- **Decision:** when a new turn finds another `GENERATING` turn with an expired lease, that turn becomes `FAILED`
  with an empty `FAILED` assistant message (fenced like the attempt-limit path) and the new turn starts; a live lease
  still answers 409. Chat reply streams use `withHeartbeat`; the interval of all SSE heartbeats is
  `note.sse.heartbeat-interval` (default 15 s).
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 10.

## 2026-10-21 — Note indexing is serialized per note and never goes back in time

- **Context:** index events of one note (a rename, then an edit) could run in parallel; the slower one, holding the
  older text, overwrote the newer index, and parallel replaces collided on the chunk unique key.
- **Decision:** the handler passes the note version it read; `JdbcRagChunkStore.replace` takes a per-note advisory
  lock and drops an index whose version is older than the stored index's `rag_chunks.content_version`. The stored
  index, not the note, is the reference, so a note changed since without new text keeps its index.
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 11.

## 2026-10-21 — Constellation note counts are aggregated in memory

- **Context:** the counting query paired every constellation with each of its ancestors in a recursive CTE, so its
  rows grew with the square of the tree depth, on every tree and sky view; no limit bounds the depth.
- **Decision:** `countNotes` reads two flat lists (constellation parents, placed notes with sub-notes) and
  `ConstellationNoteCounter` walks each placement up its ancestors in memory, stopping where the note is already
  counted. `note_constellation` gets an index on `(user_id, constellation_id)`. Tree size limits stay undecided
  (`docs/TECH_DEBT.md`, "Constellation tree size limits").
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 12.

## 2026-10-21 — Note status streams read a projection and are limited per user

- **Context:** every open status stream loaded the whole note (content included) each second, and a user could open
  any number of them against an 8-connection pool.
- **Decision:** `NoteStatusService` (split out of `NoteService`) polls `findStatusByIdAndUserId` (id, status,
  `updated_at`) and refuses a stream beyond `note.status-stream.max-per-user` (default 5) with 429
  `TOO_MANY_STATUS_STREAMS`; a slot is freed when the stream ends, fails or is cancelled. The count is per instance.
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 13.

## 2026-10-21 — Chat-note links carry their owner; renames follow the edit rules

- **Decision:** `chat_note` gets `user_id` with composite foreign keys to `chat (id, user_id)` and
  `notes (id, user_id)`, like the other cross-table references; the migration drops links across users (none can be
  created by code). A rename is refused while a summary update is pending and maps a lost concurrent write to the
  version conflict, as an edit does. A summary addendum that would grow a note past 100,000 characters fails the
  request instead of making the note uneditable. `OutboxService` reads time from an injected `Clock`.
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 14.

## 2026-10-21 — Unfixable outbox failures fail the event at once

- **Context:** summary handlers called their terminal failure handler themselves, outside a transaction, and then
  returned normally, so the event ended `COMPLETED`; a summary whose note was deleted still paid for a model call.
- **Decision:** a handler throws `NonRetryableOutboxException`; `OutboxService.recordFailure` fails the event on that
  attempt and runs the terminal handler in its transaction. The summary handler skips a note that no longer waits
  for its summary before any provider call.
- **Source:** task `docs/tasks/2026-10-21-code-review-fixes.md`, block 14.

## 2026-10-22 — Summary prompts see the note's place

- **Decision:** both summary prompts (create and update) carry a `NOTE PLACE` block after the chat: the full name
  path of every constellation of the note's top note, main first, and its parent notes from the top down, or
  "none — the user has not applied any tags yet". The worker reads it through
  `NoteHierarchyService.getPlaceDescription` when it runs, not at request time, because the note may move while the
  event waits. The system prompt tells the model to use the place for understanding and never mention it.
- **Source:** task `docs/tasks/2026-10-22-summary-place-title.md`, blocks 1–2.

## 2026-10-22 — The user may name a new summary note

- **Decision:** `SummarizeRequest.title` (CREATE only, `UPDATE` with a title is 400) follows the rename rule (≤ 50
  code points, whitespace collapsed; blank means none, over the limit 400 before anything is reserved) and is stored
  on the `GENERATING` placeholder in the request transaction. No separate column: a GENERATING note with a title was
  named by the user, since renames need `READY`. The worker then asks for a `NoteBodyDraft` (`NoteDraft` without
  `title`) in the same single provider call and adds `Note title (set by the user)` to the prompt;
  `completeChatSummary` never overwrites an existing title. A replay keeps the original title.
- **Consequences:** this replaces "the title always comes from the `NoteDraft` call" for named notes; an unnamed note
  still gets its title from `NoteDraft`.
- **Source:** task `docs/tasks/2026-10-22-summary-place-title.md`, block 3.

## 2026-10-22 — Outbox events can be debounced by key

- **Context:** the outbox had no idempotency key, so every change of a note queued its own reindex.
- **Decision:** `outbox_event.dedup_key` (nullable `text`) with a unique partial index on `PENDING` rows.
  `OutboxService.publishDebounced(type, payload, key, delay)` is one `INSERT … ON CONFLICT … DO UPDATE` that moves
  `next_attempt_at` of the pending event to now + delay, so parallel transactions never add a second one. A
  `PROCESSING` event does not hold the key, so a change made while it runs gets its own event. A failed attempt of a
  keyed event whose key is held by a newer pending event ends `FAILED` (no terminal handler) instead of retrying,
  since the pending one redoes the work. Plain `publish` is unchanged (`dedup_key` null).
- **Source:** task `docs/tasks/2026-10-22-index-place-debounce.md`, block 1.

## 2026-10-22 — Every RAG chunk carries the note's place and title

- **Decision:** `NoteIndexRequestedHandler` reads `NoteHierarchyService.getPlaceDescription` when the event runs and
  `RagService.index` starts every chunk with a header (`Constellations: …`, `Parent notes: …`, `Title: …`; lines
  without data left out), so the place shapes the embedding of each chunk, not only the first. The header counts
  toward `note.rag.chunk-size`; the text keeps at least a quarter of it. The title is no longer prepended to the text.
  Prompts and the header share `NotePlaceText`. Old notes get the header on their next reindex (no backfill).
- **Source:** task `docs/tasks/2026-10-22-index-place-debounce.md`, block 2.

## 2026-10-22 — Changed notes are reindexed an hour after the last change

- **Context:** the index now carries the note's place, so reorganizing notes would reindex (and pay for embeddings)
  on every step.
- **Decision:** `NoteIndexRequestService` queues all indexing. A completed summary note is indexed at once
  (`requestNow`, plain `publish`); every other change goes through `publishDebounced` with key
  `NOTE_INDEX_REQUESTED:<noteId>` and `note.rag.reindex-delay` (default `1h`). Changes of the place, of a parent's
  title, and of a constellation's name or position reindex the note with all its sub-notes; a content-only edit or a
  summary update only the note; a colour change nothing. Only `READY` notes are queued: a placeholder placed while
  `GENERATING` gets its place in its first index, so it pays for no second one.
- **Source:** task `docs/tasks/2026-10-22-index-place-debounce.md`, block 3.

## 2026-10-22 — The chat assistant adds to the conversation and searches notes per topic

- **Context:** the chat prompt asked the model to help the user put their own ideas into words and to offer no
  interpretation of its own, so replies paraphrased the user and ended with "why do you think so?". With
  `reasoning_effort: none` the model rarely called `searchNotes`: in a six-turn chat about a favourite series it
  searched once.
- **Decision:** `CHAT_SYSTEM_PROMPT` forbids restating the user and requires each reply to add something they did not
  say (a fact, consequence, counterexample, connection, concrete case); a question is optional and must follow from
  that addition. The model searches notes when a personal topic starts or changes, mentions a found note only when it
  changes the reply (at most once per reply, never as the opener), and says "no notes" only when the user asked about
  them. The user still picks the topics. This refines the "searches only when needed" policy of "The chat model
  searches the user's notes through a tool" into a search per personal topic or explicit request.
- **Consequences:** behavior is checked by hand, not by tests. Tool calls and found fragments are not in the history,
  so the model judges a topic change from the text alone and loses earlier fragments on later turns. If the model
  still skips the search, the next step is a search before the first message of a topic in code.
- **Source:** task `docs/tasks/2026-10-22-chat-prompt-contribution.md`.

## 2026-10-22 — A chat reply does not depend on the client's connection

- **Context:** a phone suspended the tab nine seconds into a reply, while the model was still choosing a notes
  search. The disconnect cancelled the reply `Flux`, `usingWhen` saved the turn as `FAILED`, and the reloaded page
  showed "failed to reply". The client also never got `Chat-Turn-Id`: Spring MVC 7 commits the response headers only
  with the first SSE record, and nothing was sent before the model's first event.
- **Decision:** `AssistantService` starts a generation on the first subscription and runs it to its end on its own
  subscription; the HTTP stream reads its events from a unicast sink, and a subscriber that leaves no longer cancels
  it. `cancelTurn` disposes the generation running on this instance after the turn is `CANCELED`, so Stop still
  ends the provider call. `withHeartbeat` sends its first comment at once, so every SSE stream (chat, ai-edit,
  status) commits its headers immediately.
- **Consequences:** the outcome of a turn comes only from the provider stream (or a cancel, or an expired lease). A
  cancel reaches only the instance that runs the generation; another instance's generation is still fenced out. SSE
  streams begin with `:keepalive`.
- **Source:** task `docs/tasks/2026-10-22-chat-turn-detach-retry.md`, block 1.

## 2026-10-22 — A failed or interrupted reply is retried in the same turn

- **Context:** a reply that failed or broke off could only be followed by a new message; resending the text would
  duplicate the user message in the history.
- **Decision:** `POST /chats/{chatId}/turns/{turnId}/retry?messageId=` restarts the turn when `messageId` is its
  `FAILED` or `PARTIAL` reply and the chat's latest message: under the chat lock the turn goes back to `GENERATING`
  as `attempt + 1` with a fresh lease (`ChatTurnStore.restartFinished`), the old reply is deleted, and generation
  runs on the history up to the user message. The `messageId` makes the request idempotent without a key: once the
  reply is replaced, a repeated retry replays the turn's outcome. Only the user starts a retry; the server never
  retries on its own. `maxAttempts` still bounds only the reclaim of expired leases, and a retry does not move
  `chat.updated_at`.
- **Consequences:** a summary note whose boundary is the replaced reply moves to the message before it, so the new
  reply is summarized later; a summary request still pending through that reply blocks the retry with
  `409 SUMMARY_IN_PROGRESS`, since its worker reads messages through it. A `CANCELED` ("stopped") reply is not retried.
- **Source:** task `docs/tasks/2026-10-22-chat-turn-detach-retry.md`, block 2.

## 2026-10-22 — A retry releases the summary boundary only once it is certain

- **Context:** refines "A failed or interrupted reply is retried in the same turn" after code review: the facade
  released the summary boundary before the turn was checked, so a retry that only replayed a turn still moved it.
- **Decision:** `ChatTurnService.resolveRetryRequest` takes a callback that the facade fills with
  `NoteSummaryService.releaseReplyForRetry`; it runs under the chat lock after every check, right before the reply is
  deleted. `cancelTurn` stops the running generation only when the turn ends `CANCELED`, so a reply saved just
  before a Stop still reports `done`.
- **Consequences:** every retry spends an attempt, so after `maxAttempts` attempts a turn whose lease later expires
  (a restart mid-reply) is failed instead of reclaimed by the resend after a reload; the user retries it again.
- **Source:** task `docs/tasks/2026-10-22-chat-turn-detach-retry.md` (code review).

## 2026-10-23 — A note has an emoji icon of the user's choice

- **Decision:** `notes.icon` (nullable `varchar(32)`) holds one emoji, separate from the title, so renames, the
  50-code-point title rule and search stay as they are. `NoteIconNormalizer` accepts exactly one extended grapheme
  cluster (`BreakIterator`) made only of emoji and emoji components, whose base is emoji-presented (Emoji_Presentation,
  VS16 or a keycap), so ZWJ sequences, skin tones, flags and keycaps pass and text, a bare digit or `©`, two emoji or
  combining marks are `400`. The user sets it in `SummarizeRequest.icon` (CREATE only, stored on the placeholder) and in
  `PUT /notes/{id}` (absent or null removes it, as PUT replaces the editable fields); the model never chooses one. Every
  response that names a note carries `icon` next to `title`.
- **Source:** task `docs/tasks/2026-10-22-note-icon-emoji.md`, block 1.

## 2026-10-23 — The note icon goes into the prompts and the index title line

- **Decision:** the summary prompt adds `Note icon (set by the user): 🎷` next to the user's title, the update prompt
  and the RAG header's title line show `🎷 Giant Steps` (`NotePlaceText.titleWithIcon`). Parent notes in the header and
  the prompts stay named by title only, so an icon change reindexes (debounced) only the note, not its sub-notes. The
  `NoteDraft` title rule forbids emoji, so the model never duplicates the icon in the name.
- **Source:** task `docs/tasks/2026-10-22-note-icon-emoji.md`, block 2.

## 2026-10-23 — The note icon rule checks the shape of the emoji

- **Context:** refines "A note has an emoji icon of the user's choice" after code review: a lone VS16, a lone skin
  tone or regional indicator, a digit with VS16 and repeated selectors passed as one emoji.
- **Decision:** the first code point must be an emoji that is not a component, unless the whole icon is a flag (two
  regional indicators) or a keycap (`#`, `*` or a digit, optional VS16, U+20E3). VS16 only right after a base, never
  twice; a ZWJ only between two emoji. A well-formed ZWJ sequence that is not RGI still passes (`docs/TECH_DEBT.md`).
- **Source:** task `docs/tasks/2026-10-22-note-icon-emoji.md` (code review).

## 2026-10-27 — A conclusion from an accepted explanation and a changed view lead the note

- **Context:** an update dropped the chat's main point ("I thought the finale was a plot hole, it is just subtler")
  and led with the last topic: the conclusion rested on an assistant explanation the user accepted, which the thought
  rules treated as the assistant's view, and nothing ranked a change of the user's view.
- **Decision:** `USER_THOUGHT_RULES` counts a conclusion the user draws from an accepted assistant explanation as the
  user's thought, keeping only as much of the explanation as it needs. A shared `MAIN_THOUGHT_RULES` block in both the
  create and update prompts makes a change of the user's view during the chat (from a doubt, question or opinion to a
  different one) the usual main thought, written as where they started and where they arrived, and forbids picking
  the main thought by recency.
- **Source:** branch `DE-note-summary-main-thought`.

## 2026-11-01 — "Summarize again" rewrites a summary note from its whole chat

- **Context:** prompt changes need a way to regenerate an existing note; a test tool behind the `note-resummarize`
  feature flag (`docs/DECISIONS.md`, feature flags through OpenFeature).
- **Decision:** `POST /notes/{noteId}/resummarize` (Idempotency-Key) reserves a request in the existing summary request
  store and publishes `NOTE_RESUMMARIZE_REQUESTED` (migration V18 widens the outbox type check). The flag is checked
  first, a replay included, and answers 404 when off. Only a READY `CHAT_SUMMARY` note whose chat still exists
  qualifies (`409 NOTE_NOT_RESUMMARIZABLE`, `409 NOTE_NOT_READY`); the chat comes from the note's link, and the
  request covers the chat through its latest message, even without new messages. One pending request per chat
  (`409 SUMMARY_IN_PROGRESS`) and the existing `updating` flag (any PENDING request of a READY note) need no new
  column. The worker uses the create prompt with the note's title and icon as the user's, so it asks for a
  `NoteBodyDraft`; an untitled legacy note keeps no title. RAG excludes the note itself and the old text is not
  shown. Text and boundary change in one transaction and the note is indexed at once; title, icon and place stay. A
  failure, or text over `NoteContentNormalizer.MAX_CHARS`, keeps the old text and closes the request as FAILED.
- **Consequences:** a resummarize discards the user's edits and earlier addenda by design (the web asks for
  confirmation). A failure is only in the logs, like a failed update (`docs/TECH_DEBT.md`).
- **Source:** task `docs/tasks/2026-11-01-note-resummarize.md`, block 3.

## 2026-11-01 — A user's note title sets the subject of the main thought

- **Context:** a note titled «Fishmans» led with the user's taste in psychedelia in general: nothing said what the
  user's title means, and the shared main-thought description told the model not to repeat the title.
- **Decision:** only when the user sets the title, the summary user prompt adds a rule right after the title and icon
  lines: the main thought is what the user said about the title's subject, with their reasoning, short when they said
  little; a general or unrelated title keeps the usual choice. This refines "A conclusion from an accepted explanation
  and a changed view lead the note" (2026-10-27): a change of view leads only within the title's subject, a change on
  another topic becomes the first secondary thought. `NoteBodyDraft` gets its own `mainThought` description without
  "do not repeat it"; `NoteDraft` keeps it, since its model-written title already names the main thought. Both
  prompts share `THOUGHT_DETAIL_RULES`: works, artists, people and places the user named with their evaluation stay
  grouped inside the thought they illustrate (an unrated assistant suggestion still drops out), and no secondary
  thought repeats the main thought. `USER_THOUGHT_RULES` and the secondary-thought descriptions drop a question the
  user asked for information and got answered; only a question the user left open stays.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md`, block 1.

## 2026-11-01 — A note update leads with the note's own subject

- **Context:** the update prompt picked "the most important new thought" with no notion of what the note is about.
- **Decision:** for any note (user or model title, or none), its subject is taken from its title and content. What is
  new about it is the addendum's main thought; new thoughts on other topics follow as secondary thoughts, and only
  when nothing new concerns the subject does the most important off-subject thought lead. Nothing is dropped for being
  off the subject (rejected alternative: drop it, which would lose thoughts no note keeps). This refines "A conclusion
  from an accepted explanation and a changed view lead the note" (2026-10-27) the same way as the user-title rule: a
  change of view leads only within the subject; a change on another topic becomes the first secondary thought.
- **Consequences:** a note can still collect off-subject thoughts; if that hurts, the next step is a separate note for
  them, not dropping them.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md`, block 2.

## 2026-11-01 — The note's subject is part of the main-thought rules

- **Context:** refines the two 2026-11-01 entries above after code review: the subject limit was layered on top of
  `MAIN_THOUGHT_RULES`, which still made any change of view the usual main thought, and the create prompt's "the
  line the whole chat followed" competed with the user-title rule.
- **Decision:** `MAIN_THOUGHT_RULES` itself says that when the note has a subject (a user title, or the note being
  extended) and the chat says something new about it, only a change of view within that subject leads; a change on
  another topic becomes the first secondary thought. The create prompt defers to the user-title rule when there is
  one.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md` (code review).

## 2026-11-01 — Chat recommendations: two or three, never repeated

- **Context:** recommendations in a taste chat grew into catalogs of five or six items, re-suggested items, and
  opened by paraphrasing the request ("Then you need…").
- **Decision:** `CHAT_SYSTEM_PROMPT` has a Recommendations block: two or three things, each with one line on why it
  fits what the user said, nothing already suggested in this chat unless the user brings it back, and the first
  suggestion first. The only Worse/Better example is about books (not the music topic of the manual check), and its
  Better reply opens with the first suggestion, not a connective.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md`, block 3 and code review.

## 2026-11-02 — Named works illustrate the main thought too

- **Context:** refines "A user's note title sets the subject of the main thought" after the manual check: the
  «Fishmans» note dropped The Doors, "White Rabbit" and Grateful Dead, which the user rated and which illustrate the
  main thought, because the named-works rule spoke only of secondary thoughts; a bullet kept the assistant's reason
  for liking a song the user only said they love.
- **Decision:** `THOUGHT_DETAIL_RULES` and every `mainThought` description say that rated works illustrating the main
  thought are named in its paragraphs. `USER_THOUGHT_RULES` keeps an assistant's reason out even when the user liked
  the thing it explained.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md` (manual check).

## 2026-11-02 — Rated works go to grouped secondary thoughts, not the main thought

- **Context:** replaces the works part of "Named works illustrate the main thought too": the main thought turned
  into a list of everything the user liked, and The Doors, "White Rabbit" and Grateful Dead from the first message
  still dropped out.
- **Decision:** every work the user rated is kept wherever it came up in the chat; the main thought states the
  user's view and names only the note's subject and at most one work it needs, and the rest go to secondary thoughts
  grouped by the user's evaluation; a work the main thought names gets no item of its own. The create prompt no
  longer asks for a "short" note, and `note.summary.verbosity` is `medium` (was `low`). Keeping an assistant's
  reason out stays.
- **Consequences:** notes may grow longer; checked manually.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md` (manual check).

## 2026-11-02 — Summary verbosity back to low

- **Context:** replaces the verbosity part of "Rated works go to grouped secondary thoughts, not the main thought":
  with `medium`, a note from a long chat grew into a dozen long bullets.
- **Decision:** `note.summary.verbosity` is `low` again; the prompt changes of that entry stay.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md` (manual check).

## 2026-11-02 — One topic per secondary thought

- **Context:** with `verbosity: low` a long chat still gave a dozen scattered bullets, and the Fishmans note split
  rated works into one bullet each and repeated the main thought in rewording.
- **Decision:** each secondary thought covers one topic: everything the user thinks about one work, person or topic
  goes into one item of a few sentences (was "one or two sentences" each), works rated the same way share an item,
  and no item repeats the main thought even reworded. Still no fixed limit on the number of items.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md` (manual check).

## 2026-11-02 — A long secondary thought opens with a bold topic label

- **Context:** one topic per item made items long; a reader skimming the note could not tell what each is about.
- **Decision:** the secondary-thought descriptions ask an item longer than two sentences to start with a short bold
  label naming its topic (`**Epilogue.** ...`); a shorter item has none. Inline Markdown only, so rendering and
  `formatNoteThoughts` stay as they are.
- **Source:** task `docs/tasks/2026-11-01-note-title-focus.md` (manual check).

## 2026-11-02 — User profile compiled nightly from notes

- **Context:** the chat model knew the user only through the notes search it chooses to call.
- **Decision:** one profile per user (`note.user_profile`), compiled by the model from the user's notes and sent with
  every chat reply as a system message after the system prompt, delimited as untrusted data. A nightly cron only
  queues one deduplicated outbox event per user with unread notes; the outbox handler calls the model, one batch per
  event, and queues the next batch at once while notes remain. Three prompts: initial (no profile), update (the
  whole profile is rewritten with the batch merged in, never appended to), and compact (over `max-chars`). The profile
  reads notes by an `(updated_at, id)` mark and skips notes changed within a settle delay. A batch read from an older
  profile version is dropped on save. Nobody edits the profile by hand; deletions are not followed yet.
- **Consequences:** the chat prompt cache prefix changes once a day for a user whose profile changed. A deleted note
  stays in the profile until a rebuild (epic task 2). The profile lease covers two chat calls and no embedding.
- **Source:** task `docs/tasks/2026-11-02-user-profile.md`, epic `docs/tasks/2026-11-02-user-profile-epic.md`.

## 2026-11-02 — Profile prompt: neutral headings, fewer examples, no one-off intentions

- **Context:** the first real profile (7,500 characters) opened with "Кто они" (a literal "Who they are"), guessed the
  user's gender, listed some twenty artists in one bullet, and kept one-off plans such as an album to listen to.
- **Decision:** the profile prompt names the sections Context, Interests and tastes, Views, Goals, Recurring themes
  (translated), writes without a subject or pronoun for the user, names two or three telling examples per taste, and
  keeps only lasting goals. The chat system prompt is unchanged.
- **Source:** task `docs/tasks/2026-11-02-user-profile.md` (manual check).

## 2026-11-03 — User profile rebuild in a draft, deletions flag, limit per user

- **Context:** a deleted note stayed in the profile, and the user could not refresh it from all notes; decided in
  the epic `docs/tasks/2026-11-02-user-profile-epic.md` (task 2).
- **Decision:** a full rebuild reads every note into a draft row of `note.user_profile_rebuild` with the profile
  prompts and the same refresh event; the live profile stays in use and is replaced when the last batch is read.
  Deleting a note created no later than the profile's (or a running draft's) mark stamps `last_deletion_at` in the
  delete transaction (`created_at`, so a note edited after the mark still counts); the nightly run starts a
  `DELETIONS` rebuild when the last finished rebuild of any trigger is older than 30 days. `POST
  /note/profile/rebuild` allows 2 user rebuilds per rolling 30 days, counted from the rebuild log; `DELETIONS` runs
  do not count. A profile row may hold no text: it keeps the mark, the batch shrink, and the deletion stamp.
- **Consequences:** a deleted note may stay in the profile up to about 30 days. Rebuilds of a user are serialized by
  an advisory lock and a partial unique index on the running row.
- **Source:** task `docs/tasks/2026-11-02-user-profile-rebuild.md`.

## 2026-11-03 — A failing profile batch is halved, then its single note skipped

- **Context:** replaces the "nothing to undo" part of "User profile compiled nightly from notes": a batch the model
  always failed on stopped the profile for good (TECH_DEBT).
- **Decision:** when a refresh event fails for good, its batch budget (characters and notes) is halved and the next
  event waits `note.profile.shrink-retry-delay` (1 hour), so a short provider outage does not cut a batch down to a
  healthy note; a batch of one note that fails is skipped past the mark (the draft's while a rebuild runs) with an
  `error` log naming the note. A saved batch resets the shrink.
- **Consequences:** an outage of about eight hours or more can skip one healthy note.
- **Source:** task `docs/tasks/2026-11-02-user-profile-rebuild.md`.

## 2026-11-03 — Summary prompts get the user profile as background

- **Decision:** the create, update, and resummarize user prompts carry the profile in a fenced `USER PROFILE` block
  after the note place; the system prompts say it only helps understand the user and nothing from it goes into the
  note unless the chat says it.
- **Source:** task `docs/tasks/2026-11-02-user-profile-rebuild.md`.

## 2026-11-03 — Profile prompt: positions, not reviews; themes not repeated

- **Context:** refines "Profile prompt: neutral headings, fewer examples, no one-off intentions": the first rebuilt
  profile turned Views into reviews of single works (seasons, characters, a sequel's ending), repeated Views under
  Recurring themes, and named some ten artists across the music bullets.
- **Decision:** Views states general positions once each; a judgment of one work keeps only the lasting preference it
  shows, with the work as one example at most; at most three works, artists, or places per section; Recurring themes
  holds only what the sections above do not state. The nightly run also leaves alone a user whose refresh event
  already waits or runs, so a halved batch keeps its delay and no second event reads the same batch.
- **Source:** task `docs/tasks/2026-11-02-user-profile-rebuild.md` (manual check).

## 2026-11-03 — A lone failing note gets one delayed try; halving never cuts a note

- **Context:** refines "A failing profile batch is halved, then its single note skipped" after the code review: a
  batch of one unread note was skipped at its first terminal failure, so a short outage could drop a healthy note,
  and a halved character budget cut a long note whose rest was then never read.
- **Decision:** a lone note is skipped only when it fails again after one delayed (`shrink-retry-delay`) try;
  halving narrows how many notes a batch takes but cuts a long first note no shorter than the full budget does. A
  finished rebuild resets the live profile's shrink. `finishRebuild` finishes a rebuild only when its own draft has
  nothing left (a rebuild started after the caller found no batch is queued instead), and the last live batch queues
  a rebuild that started while it was read.
- **Source:** task `docs/tasks/2026-11-02-user-profile-rebuild.md` (code review).

## 2026-11-03 — About me and profile rules; changed rules applied at once

- **Context:** the user could shape the profile only through notes; decided in the epic
  `docs/tasks/2026-11-02-user-profile-epic.md` (task 3).
- **Decision:** the user's description and rules live in `note.user_profile_input` (not columns of
  `note.user_profile`, so saving them never conflicts with the generator's `@Version`; not user-service, so a chat
  turn needs no gRPC call). The description goes to the chat, the summaries and the profile prompts as is and never
  rewrites the profile; the rules go only to the profile prompts and win over its default writing rules. Rules carry
  a version; the profile and a rebuild draft store the version they were written under. A save of changed rules queues
  a refresh at once under the profile's dedup key unless one is processing; a refresh with no notes to read brings a
  text behind the rules in line with them (conform prompt over the current text, no notes reread), every save checks
  whether the rules moved on meanwhile and queues another. Applying that fails for good is stored as
  `rules_failed_version` and shown to the user; the nightly run retries every profile behind its rules.
- **Consequences:** bringing in line cannot restore what earlier generalization dropped; the Rebuild button rereads
  the notes for that. Saving rules moves a waiting refresh with a halved batch's delay to now.
- **Source:** task `docs/tasks/2026-11-03-user-profile-rules.md`.

## 2026-11-03 — Changed rules queue a refresh even beside a running one

- **Context:** replaces "a refresh at once under the profile's dedup key unless one is processing" in "About me and
  profile rules; changed rules applied at once": the code review found that a running refresh which had already checked
  the rules left newer rules unapplied until the nightly run.
- **Decision:** saving changed rules always queues a refresh. A parallel run costs one model call; the version checks
  keep one result, and the losing save checks the rules again. A failure for good is shown to the user only when no
  refresh waits: one queued by newer rules has not been tried yet.
- **Source:** task `docs/tasks/2026-11-03-user-profile-rules.md`, code review.


## 2026-11-03 — Chat and note lists are keyset pages by last change

- **Context:** `GET /chats` and `GET /notes` returned every row; notes were ordered by creation, so an edited note
  stayed where it was created.
- **Decision:** both lists order by `updated_at DESC, id DESC` and return `{items, nextCursor}` pages (default 30,
  1..100, else `400`). The cursor is an opaque URL-safe string (`ListCursor`: microseconds since epoch and id, the
  precision Postgres keeps, so a cursor built from a read row compares exactly); the next page is `(updated_at, id) <
  cursor`, and `limit + 1` rows tell whether one exists. A broken cursor or a time Postgres cannot bind is `400`.
- **Consequences:** an item changed while the user scrolls moves above the loaded pages and shows after the list is
  reloaded from the first page; pages after the cursor never repeat or skip unchanged items. Other lists (constellation,
  unplaced, sub-notes, chat ↔ note links) still return every row.
- **Source:** task `docs/tasks/2026-11-03-keyset-lists.md`.

## 2026-11-03 — The note list is read as keyset positions, then loaded by id

- **Decision:** `NoteListStore` (`NamedParameterJdbcTemplate`) assembles the list's `WHERE` per call and returns the
  page's `(updated_at, id)` positions; `NoteService` loads those notes through JPA and keeps their order, skipping one
  deleted in between. Every page carries `total`, a `COUNT(*)` of the user's notes, for the list's counter.
- **Consequences:** a list filter (next: constellations, recursive) is one more SQL condition, with no JPA entity
  mapping in the store; Spring Data `Specification` was rejected for lacking recursive CTEs. A note changed between the
  two reads keeps its old position in that page.
- **Source:** task `docs/tasks/2026-11-03-keyset-lists.md`, epic `docs/tasks/2026-11-03-keyset-lists-epic.md`.

## 2026-11-03 — Pinned chats and notes live in a `pinned_at` column, outside the keyset pages

- **Context:** the user pins up to 15 chats and 15 notes to show them in a PINNED group above the lists; an old pinned
  item would otherwise sit on a later page.
- **Decision:** `note.chat` and `note.notes` get a nullable `pinned_at` (V23). `GET /chats/pinned` and
  `GET /notes/pinned` return the pinned items, last pinned first; the keyset pages filter `pinned_at IS NULL`, while the
  note `total` still counts every note. `PUT /{id}/pin` and `DELETE /{id}/pin` are idempotent; pinning past
  `PinLimit.MAX` (15 per user and kind) is `409 PIN_LIMIT_REACHED`. The limit is checked inside the pinning `UPDATE`
  under a per-user advisory lock (`pins:<kind>:<userId>`). The column is written only by native updates that leave
  `updated_at` and `version` alone and is mapped `insertable = false, updatable = false`.
- **Consequences:** pinning neither reorders the lists nor conflicts with an open note edit, and a JPA save of an item
  loaded before the pin cannot undo it. Deleting an item drops its pin. Manual ordering of pins would need another
  column. Chosen over a polymorphic `pins` table, which has no foreign key to clean up deletes.
- **Source:** task `docs/tasks/2026-11-03-pin-chats-notes.md`.

## 2026-11-03 — The note list filters by constellation subtrees

- **Context:** task 2 of the keyset lists epic; the Notes page needs a filter by one or several constellations.
- **Decision:** `GET /notes` takes repeated `constellationId` (at most 50, else `400`). The filtered list is the union
  of the given constellations with all their sub-constellations, the notes placed in any of them (main or not), and
  every sub-note of those notes, each once, in the same keyset order and cursor. One recursive CTE in `NoteListStore`
  serves the page and its count; every step is filtered by the owner, so a missing or foreign id adds nothing (no
  `404`: a filter kept in the browser's URL must not break the list after a constellation is deleted). The page
  carries `total` (the filtered list) and `allTotal` (all the user's notes, counted once more only with a filter).
- **Consequences:** no new indexes: the CTE walks `constellations (parent_id)`, `note_constellation (user_id,
  constellation_id)` and `notes (parent_note_id)`, and pages over `notes (user_id, updated_at, id)`. The page and
  its count each walk the subtree once.
- **Source:** task `docs/tasks/2026-11-03-notes-constellation-filter.md`, epic `docs/tasks/2026-11-03-keyset-lists-epic.md`.

## 2026-11-04 — The constellation filter applies to the pinned notes too

- **Context:** after merging pinned notes into the filter branch, the Notes page showed every pinned note above a
  filtered list, while the filter's own pinned notes were in no list.
- **Decision:** `GET /notes/pinned` takes the same `constellationId` filter as `GET /notes`; `NoteListStore.findPinned`
  reads it with the same CTE, last pinned first. Pages stay without pinned notes, filtered or not, and `total` keeps
  counting them, so "`total` of `allTotal`" counts the Pinned group with the rows.
- **Source:** task `docs/tasks/2026-11-03-notes-constellation-filter.md` (merge of main, user's choice).

## 2026-11-08 — Manual notes are created under an idempotency key with a body fingerprint

- **Context:** the Notes screen gets a "New note" action; a lost response must not leave a second note behind.
- **Decision:** `POST /notes` requires `Idempotency-Key`. `notes` stores it with a SHA-256 fingerprint of the
  normalized title, content and icon (`ManualNoteFingerprint`, length-prefixed fields) under
  `UNIQUE (user_id, idempotency_key)`; summary notes keep both `NULL`. The insert is a native `INSERT … ON CONFLICT DO
  NOTHING` that sets the audit columns itself. A retry with the same fingerprint returns the stored note (`201`, no
  second index request); another body is `409 IDEMPOTENCY_KEY_REUSED` with `details.noteId`, so the client can link
  to what was already saved instead of silently showing the first version.
- **Consequences:** the fingerprint is the body at creation; later edits do not change it, so a retry after an edit
  still returns the note as it is now. Deleting a note deletes its row and key, so a retry after a delete creates the
  note again (the user pressed Save on that text; accepted after the code review).
- **Source:** task `docs/tasks/2026-11-08-manual-note-create.md`, block 1.

## 2026-11-08 — A new chat is named by the model, in parallel with its first reply

- **Context:** the first-message title (a truncated first line) is often long and unspecific. This replaces "no
  provider call for chat titles" from the initial-chat rules.
- **Decision:** when `POST /chats` creates a chat (not a replayed key), `ChatTitleService` calls the chat model once,
  without tools (`note.chat-title`: `reasoningEffort`/`verbosity` low, first 2,000 code points of the message), after
  the creating transaction commits and independent of the client's subscription. The answer is cleaned by
  `TitleNormalizer.normalizeModelTitle` and stored only while `chat.title_source = 'FIRST_MESSAGE'` (a plain UPDATE
  that leaves `updated_at` and `version` alone), so a rename (`USER`) always wins and a concurrent rename does not
  fail. The stored title goes to the first turn's SSE stream as `title` (`{"title"}`), merged with the reply's
  events: it may come before or after `done`/`error`, and the stream stays open until it comes or
  `note.chat-title.timeout` (10 s, counted from the start of the title call) passes. A late, blank or failed title is dropped (WARN with the chat id only); the
  first-message title stays and no event is sent.
- **Consequences:** the title runs in memory, not through the outbox: a restart loses it, and the first-message title
  stays. Old chats are not renamed. The first turn's stream can outlive its `done` by up to the timeout.
- **Source:** task `docs/tasks/2026-11-08-auto-chat-title.md`, blocks 1–3.

## 2026-11-09 — A note poster is a link the server never fetches

- **Context:** notes get a poster image before there is object storage (S3).
- **Decision:** `note.notes.poster_url` holds an https link that only the browser loads. The server checks its shape
  (`PosterUrlNormalizer`: https, a host, no credentials, at most 2048 characters) and never downloads it, so there is no
  SSRF and nothing to store; whether it loads and is big enough is the SPA's check. `PUT/DELETE /notes/{id}/poster`
  write it through JDBC without touching `version` or `updated_at` (as pins do), so saving a poster never conflicts
  with an open text edit.
- **Consequences:** a dead link is the SPA's "image unavailable" state; the server cannot tell. Moving to S3 needs new
  columns and a data migration.
- **Source:** task `docs/tasks/2026-11-09-note-poster.md`, blocks 1–2.

## 2026-11-10 — A note poster lives in its own table with its crop frames

- **Context:** the poster gets two crop frames (the panel's 2:3 frame and the sky avatar's circle); object storage
  will add more poster fields later. Replaces the `note.notes.poster_url` column of "A note poster is a link the server
  never fetches"; the rest of that entry stands.
- **Decision:** `note.note_posters` (`note_id` PK, FK `ON DELETE CASCADE`; `url`; `crop jsonb`) holds the poster;
  V27 moves the old links there and drops the column. `crop` is `PosterCrop` — `poster` and `avatar` rectangles
  `x, y, w, h` in fractions of the image (the avatar as the square around its circle), null for centred defaults. The
  server never knows the image's size, so `PosterCropValidator` checks only finite values inside 0..1 with `w, h > 0`;
  no CHECK constraints, since only this service writes the column. `PUT /notes/{id}/poster {url, crop?}` replaces
  link and crop together (no crop = defaults); it is an owner-checked upsert in `NotePosterStore`. Every response
  about one note carries `poster`; lists leave it out (`NoteResponse.posterUrl` is gone).
- **Consequences:** one extra primary-key read per single-note response. Moving to S3 changes only `note_posters`.
- **Source:** task `docs/tasks/2026-11-10-note-poster-crop.md`, blocks 1–2.

## 2026-11-10 — `SCHEMA.md` is generated from the migrated schema

- **Context:** 27 append-only migrations make the current `note` schema hard to read.
- **Decision:** `module/note/note-app/SCHEMA.md` holds the schema after all migrations, grouped into sections by
  `NoteSchemaSections` (test code). Each table is a Markdown table of columns (type, null, default, PK/FK marks)
  followed by its constraints and indexes, read from `pg_catalog` (`format_type`, `pg_get_constraintdef`,
  `pg_get_indexdef`) rather than `pg_dump`, whose output is a sequence of `ALTER` statements, not a readable table.
  `NoteSchemaSnapshotIntegrationTest` renders it and compares it with the file;
  `./gradlew :note:updateSchemaSnapshot` rewrites it. A table without a section, a mapped table that is gone, or a
  schema object that is neither a table's nor an extension's fails the test.
- **Consequences:** every migration commit also carries the regenerated `SCHEMA.md`; CI's `integrationTest` catches a
  forgotten one.
- **Source:** task `docs/tasks/2026-11-10-note-schema-snapshot.md`, block 1.

## 2026-11-10 — The test Postgres image is pinned by digest

- **Context:** the `pgvector/pgvector:0.8.2-pg18-trixie` tag is rebuilt for new Postgres 18.x releases, and a newer
  Postgres can print the same definitions differently.
- **Decision:** `TestContainersConfiguration` uses that tag's index digest (multi-arch). An image update is deliberate
  and comes with `updateSchemaSnapshot`.
- **Source:** task `docs/tasks/2026-11-10-note-schema-snapshot.md`, block 1.

## 2026-11-10 — Transcriptions in flight are capped per instance; only their path takes large bodies

- **Context:** with virtual threads nothing bounds concurrent requests, a recording (up to 10 MB) is held in memory
  for the provider call, and nginx let any `/note/` path send 12 MB, so parallel large requests could exhaust the heap
  (2026-11-10 review).
- **Decision:** `SpeechTranscriptionService` holds a semaphore of `note.speech.max-concurrent` (4) and answers one more
  recording with `429 TOO_MANY_TRANSCRIPTIONS` at once, without queueing. Emptiness and size are checked from the
  part's length before the place is taken and before the bytes are read, so a recording no retry can help is never
  told to try again. In the `web` nginx only `/note/speech/transcriptions` accepts 12 MB; the rest of `/note/` accepts
  2 MB. This replaces "nginx allows 12 MB bodies under `/note/`" of the 2026-10-17 dictation entry.
- **Consequences:** the cap is per instance, not per user: one user can hold every place (per-user quotas are tech
  debt). The 429 arrives after nginx and Tomcat have received the body to disk; it bounds memory, not traffic.
- **Source:** task `docs/tasks/2026-11-10-review-fixes.md`, block 3.

## 2026-11-10 — A note status stream takes its slot when it is subscribed

- **Context:** the slot was taken when `streamNoteStatus` was called and freed in the stream's `doFinally`; a returned
  stream that was never subscribed (the response failed first) kept its slot until restart (2026-11-10 review).
- **Decision:** the call only checks the limit and still answers 429 `TOO_MANY_STATUS_STREAMS` as JSON; the slot is
  taken in `Flux.defer` at subscription. This refines the 2026-10-21 entry "Note status streams read a projection and
  are limited per user".
- **Consequences:** of streams opened at the same moment, the one over the limit ends with an error inside the
  already open SSE response (after the first keepalive) instead of a JSON 429; the client reconnects and gets the 429.
- **Source:** task `docs/tasks/2026-11-10-review-fixes.md`, block 2.

## 2026-11-12 — A chat has one main summary note, marked on its link

- **Context:** a chat may now produce notes branched from its unsummarized tail (`docs/tasks/2026-11-12-summary-new-note.md`),
  so "the latest READY summary note" no longer names the note that Summarize updates.
- **Decision:** `chat_note.main` marks the chat's main note, one per chat by a partial unique index (V28). The current
  summary is the main link's note when it is a READY `CHAT_SUMMARY` note, and that link's
  `summarized_through_message_id` is the chat's boundary. A first Summarize marks its placeholder and takes the mark
  from a failed earlier attempt in the same transaction. The migration marks the latest READY summary of each chat,
  else the one still being written. Rejected: columns on `chat` (every boundary reader changes, and deleting the note
  must reset them by hand) and deriving "the oldest READY note" (a branch would silently become the main note).
- **Consequences:** this replaces "the current note is the chat's latest READY `CHAT_SUMMARY` note" (2026-10-15).
  Deleting the main note drops the link with the boundary, so the next Summarize creates a new main note from the
  whole chat; an older READY note of the same chat no longer takes over. The backfill has no automated test.
- **Source:** task `docs/tasks/2026-11-12-summary-new-note.md`, block 1.

## 2026-11-12 — Summarize can branch a new note from the chat's unsummarized tail

- **Context:** a new topic inside a chat (a new album in a chat about an artist) blurred the chat's note; creating a
  second note was deferred on 2026-10-15 because the model could not tell a new topic from a duplicate. Now the user
  decides and names the note.
- **Decision:** `SummaryMode.BRANCH` (target = the main note, place, title and icon like `CREATE`) reserves a
  `GENERATING` note linked without the `main` mark and publishes `NOTE_SUMMARY_BRANCH_REQUESTED`, a new event type so
  that an instance claims it only once it can handle it. The worker sends the messages after the boundary and the
  main note's text as already recorded, with the create schema (`NoteDraft` / `NoteBodyDraft`). The chat has one
  boundary: completing a branch moves the main link's boundary too. The branch therefore keeps every thought of those
  messages; a thought of the main note that they refine or reverse is kept, only a plain repeat is dropped. A branch
  never becomes the main note. Rejected: a boundary per note (duplicates between notes would depend on the prompt
  alone, and Summarize would stay available right after a branch).
- **Consequences:** a thought about the main note's subject can end up only in a branch. A main note deleted while
  the branch waits leaves it written from the messages alone, and the chat without a boundary. "Summarize again" is
  unchanged: on a branch it rewrites the note from the whole chat and moves only that link's boundary
  (`docs/TECH_DEBT.md`). A terminal failure handler reads the stores directly, like the others: `OutboxService`
  depends on them, so they cannot depend on `NoteSummaryService`.
- **Source:** task `docs/tasks/2026-11-12-summary-new-note.md`, blocks 2–3.

## 2026-11-13 — A branch re-checks the chat's boundary once it holds the pending slot

- **Context:** the facade reads the main note's boundary before reserving the request; an update that finishes in
  between moves the boundary, and a branch built on the old one would save the same messages a second time.
- **Decision:** `requestChatSummaryBranch` reads the current summary again after `reserve` succeeds (the pending slot
  now blocks every other request of the chat) and rolls the whole request back with `409 SUMMARY_NOTE_CONFLICT` when
  the main note or its boundary changed. An update needs no such check: `applyChatSummaryUpdate` already fails a
  request whose boundary moved.
- **Source:** task `docs/tasks/2026-11-12-summary-new-note.md`, code review.

## 2026-11-17 — A summarized chat sends its notes and the tail, with an overlap

- **Context:** every turn sent the whole chat history. Summary notes hold only the user's thoughts
  (`USER_THOUGHT_RULES`), never the assistant's replies, so cutting the history exactly at the boundary would make the
  model forget what it just said.
- **Decision:** while the chat's main note is READY with a boundary and at least one READY `CHAT_SUMMARY` note of the
  chat has text, a turn sends the system prompt, the user's background, one system message with those notes (the
  main note first, then branches by creation; `ChatPrompts.chatNotesMessage`), and then the messages: an overlap of up
  to `note.assistant.context.overlap-messages` (6) non-empty messages through the boundary, the oldest dropped until
  they fit `overlap-max-chars` (8000), followed by every message after the boundary. The current turn's question is
  always sent, outside the overlap. Otherwise, and when the boundary is not among the messages (WARN), the whole
  history goes as before. `NoteSummaryService.findChatContext` reads the notes and the boundary in one query; the chat
  domain gets it as a function from `ChatFacade`, which `ChatTurnService` calls after reserving the turn, and on a
  retry after `releaseReplyForRetry` moved the boundary. `searchNotes` leaves out every note of the chat. Each turn
  logs `context boundary= notes= noteChars= overlap= tail= skipped=`, counts only. Rejected: a strict cut (the model
  loses its last replies), only the main note (branch topics reachable only by search), and a separate summary of the
  assistant's replies (another model call and storage).
- **Consequences:** the prompt prefix stays stable between summaries, so `promptCacheKey` misses once after a
  Summarize, an Update, a branch or a note edit. Note text has no size limit yet (the unsummarized-tail limit is the
  next epic task). The overlap repeats part of what the notes hold. A branch rewritten by "Summarize again" from the
  whole chat may also cover tail messages; that duplication is accepted. The chat history is still loaded whole from
  the database and cut in memory.
- **Source:** task `docs/tasks/2026-11-17-chat-context-summary.md`, blocks 1–2.

## 2026-11-18 — A chat's unsummarized tail has soft and hard limits, computed on read

- **Context:** after the chat context moved to notes, a long unsummarized tail makes notes worse and Summarize reads
  it whole. The limit is about note quality, not the model window.
- **Decision:** the tail is the chat's messages after the READY main note's boundary, or all of them without one; its
  size is the sum of `char_length(content)` of user and assistant messages, computed by a query on each new turn and
  on the latest message page, never stored. `note.assistant.tail` sets `soft-chars` (40 000; the UI suggests
  Summarize), `hard-chars` (60 000) and `summary-input-chars` (80 000). `ChatTurnService` refuses a new turn with
  `409 CHAT_TAIL_LIMIT` under the chat lock, before reserving it, when the tail plus the new message passes
  `hard-chars`; an empty tail takes any message. Replays, reclaims and retries are never refused, and a reply already
  generating always finishes. The latest page carries `tail {chars, softChars, hardChars, summaryInputChars,
  summarizing}`. Rejected: a counter or flag on `chat`, which every boundary move (Summarize, update, branch,
  retry, main note deletion) would have to keep in step.
- **Consequences:** one aggregate query per turn and per latest page over the `(chat_id, …)` messages. A chat over the
  hard limit stays blocked until a Summarize moves the boundary.
- **Source:** task `docs/tasks/2026-11-17-chat-tail-limit.md`, block 1.

## 2026-11-18 — A Summarize longer than one call runs as a chain of whole-turn chunks

- **Context:** a deleted main note or an old chat makes the whole chat the tail, and Summarize must neither send a chat
  of any size to the model nor drop the user's messages.
- **Decision:** a Summarize (first, update or branch) of more than `note.assistant.tail.summary-input-chars` of chat
  messages asks only for the first chunk: whole turns from the start of the tail while they fit, at least one turn
  (`ChatSummaryChunks`). Its outbox payload keeps the chat's latest message as `targetMessageId`. The handler computes
  the next chunk (by message id, so a retry that removed the target ends the chain before it) and passes it to
  `completeChatSummary` / `applyChatSummaryUpdate`, which, where the step leaves PENDING, reserves an update of the
  same note under a server-made key and publishes it: the chat's one pending slot passes on in one transaction, and a
  redelivered step queues nothing. Nothing new continues the chain; a failed step ends it, keeping what was applied,
  and the next Summarize goes on from the boundary. A branch chain updates the branch, and each step also moves the
  main note's boundary (the chat's one boundary), failing if that boundary moved elsewhere. The limit counts chat
  messages only; the note text, related notes and the profile come on top. An event without a target is one step.
  Rejected: all chunks in one event (calls outlive the outbox lease, a failure redoes everything) and taking only the
  latest messages (the user's earlier thoughts would be lost).
- **Consequences:** a note is partly written while its chain runs. A note at the 100 000-character limit stops the
  chain and keeps the chat blocked (`docs/TECH_DEBT.md`). "Summarize again" keeps reading the whole chat.
- **Source:** task `docs/tasks/2026-11-17-chat-tail-limit.md`, block 3.

## 2026-12-03 — OpenAI Responses for text generation

- **Context:** The eval baseline is Chat Completions at `40af25cce5a2e806d1fb5af325800929590074cb`
  (Spring Boot 4.2.0, Spring AI 2.1.0). Use that revision's prompt builders, draft schemas and
  `src/main/resources/application.yaml` to reproduce the old requests.
- **Decision:** Auto-configure one stateless OpenAI Responses model for the shared `ChatClient`.
  Preserve the baseline model `gpt-5.6-luna` (`OPENAI_CHAT_MODEL` override), omit temperature, and keep
  the per-purpose reasoning/verbosity pairs: chat `none/low`, title `low/low`, AI edit `low/medium`,
  summary `medium/low`, and profile `medium/medium`. The chat keeps the chat ID as its prompt cache key
  and `searchNotes` as a local function. The text SDK timeout and retry count stay at 60 seconds and 2 retries.
- **Consequences:** Spring AI replays the prompt and tool results within the request loop; native summary schemas
  travel in `text.format`. The subsequent eval can compare the baseline and Responses with the same model inputs.
- **Source:** `docs/tasks/2026-12-03-spring-ai-responses.md`.

## 2026-12-03 — Responses and embedding budgets for leases

- **Context:** The chat-turn policy used generic Spring HTTP client settings. Spring AI builds its OpenAI clients
  with SDK settings resolved from the model and common properties.
- **Decision:** Chat-turn and outbox leases share the SDK call budgets. Include all attempts and the SDK's
  eight-second cap on each retry delay, including `Retry-After`. A turn lease covers one Responses round and
  one embedding call; each search tool result that can trigger another round refreshes it under the same fence.
- **Consequences:** With the shipped configuration the summary and chat leases are 343.2 seconds. Application-level
  turn and outbox attempt limits still apply independently.
- **Source:** `docs/tasks/2026-12-03-spring-ai-responses.md`.

## 2026-12-03 — Evaluate chat replies and new summaries in a standalone Gradle task

- **Context:** The service needs repeatable quality comparisons for provider, prompt, and generation changes.
- **Decision:** Use a dedicated source set with the note service's prompt code, synthetic context and tool results, an
  eval-only Chat Completions control, and a blind model rubric. Keep full results in a local history identified by
  revision, corpus, and judge. Use explicit live runs for the two covered generation paths.
- **Consequences:** Ordinary automated checks need no provider credential. Quality comparisons include individual
  criteria and replies alongside overall averages. Local reports can be linked to a PR without publishing model text.
- **Source:** Task `2026-12-03-note-prompt-eval.md`.

## 2026-12-04 — Finalize chat replies from the provider's terminal generation

- **Decision:** Preserve Spring AI's last informative finish category across streamed chunks. Save truncated or
  interrupted text as `PARTIAL` and an interruption without text as `FAILED`. A completed provider refusal is a
  completed chat reply. A tool request can lead to another generation before the turn finishes.
- **Consequences:** Publish the saved status through the existing SSE events. Record unknown provider finish
  categories with technical identifiers and status only. The existing error, cancellation, and fencing paths apply.
- **Source:** Task `2026-12-04-chat-web-search.md`.

## 2026-12-04 — Isolate public web search within a chat attempt

- **Decision:** Expose `searchWeb` as a local chat tool with one external search per attempt. Send the public
  phrase to a dedicated Responses model with OpenAI's hosted search, a 15-second timeout and no SDK retries.
  Keep the main model's settings. Resolve numbered Markdown citations on the server from the tool's URL annotations.
- **Consequences:** Separate tool rounds cannot reset the search budget. The main conversation is kept out of the
  search request. Spring AI 2.1 applies SDK retries at model construction, so search has its own SDK client.
- **Source:** Task `2026-12-04-chat-web-search.md`.

## 2026-12-04 — Store public evidence with its chat turn

- **Decision:** Save bounded web evidence in the owning turn after a successful fenced completion. Include it beside
  the turn's messages in the ordinary chat history window and charge it against that window's character budget.
- **Consequences:** Follow-up questions can cite saved evidence. The browser and summary worker continue to receive
  ordinary chat messages. The summary boundary limits what the chat model receives without deleting saved evidence.
- **Source:** Task `2026-12-04-chat-web-search.md`.

## 2026-12-04 — Keep source annotations attached to their original web text

- **Decision:** Read the native Responses output for the isolated web request, using the OpenAI client configured
  from Spring AI properties. Citation offsets are local to an output text part. Resolve them before grouping by URL.
  Expand numbered references to inline Markdown during streaming, including before transport interruptions.
- **Consequences:** Each citation points to an annotated source. Saved evidence enters subsequent Responses
  requests as assistant history. The main conversation and its tool loop continue to use Spring AI.
- **Source:** Task `2026-12-04-chat-web-search.md`.

## 2026-12-04 — Make external chat search opt-in

- **Decision:** Evaluate `chat-web-search` with the turn owner's ID once per generation attempt, defaulting to off.
  Add the web tool and its instructions only when enabled. The flag is server-side.
- **Consequences:** Disabling the flag stops new attempts from making metered web calls while leaving notes search
  and previously retrieved evidence available.
- **Source:** Task `2026-12-04-chat-web-search.md`.

## 2026-12-04 — Keep source URLs in the original cited reply

- **Context:** This narrows the earlier decision to let follow-up replies cite saved evidence.
- **Decision:** Render a clickable link while the lookup result is in memory. Persist factual excerpts, source titles,
  and retrieval time without URLs. Remove generated web links from the model's copy of assistant history.
- **Consequences:** The original reply keeps its links in chat history. Follow-ups can reuse the facts without a new
  lookup and without generating another link. Previously saved evidence is stripped when used by the model.
- **Source:** Task `2026-12-04-chat-web-search.md`.

## 2026-12-04 — Delimit inserted chat and note prompt context

- **Decision:** Preserve provider message roles for chat replies. Use XML-style delimiters for inserted reference
  material and text transcripts in summary requests, indicating who wrote each transcript message. Escape markup
  characters in inserted text and keep block boundaries on separate lines.
- **Consequences:** Prompt formatting makes transcript and reference boundaries explicit without changing the note
  output format or the diagnostic log configuration.
- **Source:** Task `2026-12-04-chat-web-search.md`.

## 2026-12-06 — Default the OpenAI text model to GPT-6 Luna

- **Context:** The Responses migration preserved GPT-5.6 Luna as its comparison baseline. The December 6
  GPT-6 Luna evaluation is the baseline for subsequent sampling experiments.
- **Decision:** Default new deployments to `gpt-6-luna` in the note-service configuration and environment
  template. Keep `OPENAI_CHAT_MODEL` as an explicit override and retain the current per-purpose reasoning settings.
- **Consequences:** Deployments with an explicit model override must update that value to use the new default model.
  The chat-temperature experiment is confined to the manual evaluation runner.
- **Source:** Task `2026-12-06-prompt-eval-html-history.md`.

## 2026-12-06 — Let chat replies follow the shape of the conversation

- **Decision:** Allow a brief reaction, a concrete observation, or a specific open question when the user shares an
  impression. Show the difference between repetitive replies and replies that develop new details using the same
  example turns. Keep direct requests direct.
- **Source:** Task `2026-12-06-chat-dialogue-prompt.md` and the saved manual temperature comparison.

## 2026-12-07 — Ground reply variety in the previous turn

- **Context:** Supersedes the conversational prompt experiment recorded on December 6. The review found that
  expanding the guidance on questions could lead to asking one at the end of several consecutive turns.
- **Decision:** Use the original chat prompt with one added rule. Consider the previous reply and avoid repeating
  the same conversational move when the latest turn calls for something different.
- **Source:** Task `2026-12-06-chat-dialogue-prompt.md`.

## 2026-12-07 — Match the user's tone in chat

- **Context:** The manual comparison of the previous prompt experiment highlighted unwanted poetic
  interpretations of an ordinary observation.
- **Decision:** Test the original chat prompt with guidance to follow the user's tone, use plain language for
  ordinary conversation, and develop concrete distinctions when analysis helps. This candidate replaces the
  previous experiment's instruction on consecutive conversational moves.
- **Source:** Task `2026-12-06-chat-dialogue-prompt.md`.

## 2026-12-07 — Let a brief response carry a conversational turn

- **Context:** The tone-only experiment did not remove the repeated figurative interpretations of ordinary
  observations.
- **Decision:** Test the original chat prompt with a focused change. A brief response to a concrete detail or one
  focused question can stand on its own. Add a new idea when it advances the conversation.
- **Source:** Task `2026-12-06-chat-dialogue-prompt.md`.

## 2026-12-07 — Share the chat temperature with evaluation

- **Decision:** Set `note.assistant.temperature` to `1.0` in the application YAML. Apply the validated setting
  per chat reply in both the service and the evaluation runner. The summary and judge keep their existing options.
- **Consequences:** Change the YAML for temperature experiments. New evaluations use three repeats and two
  concurrent cases by default. The report records the configured chat temperature alongside the model.
- **Source:** Task `2026-12-07-chat-temperature-config.md`.
