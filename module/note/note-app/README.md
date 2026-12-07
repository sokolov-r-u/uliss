# Note service

`module/note/note-app` (`:note`, package `io.uliss.note_service`) owns persistent chats,
asynchronous chat summaries, notes, and per-user retrieval-augmented generation (RAG).
`uliss.web.path-prefix: /note` makes the `:security` `WebMvcPathPrefixConfig` add `/note` to every REST controller.

See [REQUEST_FLOWS.md](REQUEST_FLOWS.md) for endpoint call order, transaction boundaries, chat-turn
states, and asynchronous summary/indexing diagrams.
See [SCHEMA.md](SCHEMA.md) for the current `note` database schema grouped by area; it is generated from the
migrations, never edited by hand.

## AI providers and configuration

Text generation uses the provider-neutral Spring AI `ChatClient` with OpenAI Responses
(`/v1/responses`, `spring.ai.openai.chat.api=responses`). Model and SDK settings are under
`spring.ai.openai.responses`; `OPENAI_CHAT_MODEL` overrides the default `gpt-6-luna`.
RAG uses Spring AI's `EmbeddingModel` with OpenAI `text-embedding-3-small` at 1536 dimensions;
`OPENAI_EMBEDDING_MODEL` overrides it. The required credential is `OPENAI_API_KEY`.

`spring.ai.model.chat=openai` and `spring.ai.model.embedding=openai` select the providers.
The text scenarios pass their configured reasoning effort and verbosity per call. Chat uses `none`,
title and AI edit use `low`, and summaries and profile use `medium`. Chat replies set `promptCacheKey` to the
chat ID for reuse of the notes and history prefix. DeepSeek is inactive. Selecting it as a chat provider
also requires adapting the per-call options listed in [AGENTS.md](AGENTS.md).

Dictation uses Spring AI's `TranscriptionModel` (`OpenAiAudioTranscriptionModel`, auto-configured) with
`gpt-4o-transcribe`; `OPENAI_TRANSCRIPTION_MODEL` overrides it (for example `gpt-4o-mini-transcribe`). The language is
not passed, so the model detects it.

`LOG_LEVEL_AI=debug` logs every model request (system prompt, history, RAG chunks, user prompt) and its full response
untruncated through Spring AI's `SimpleLoggerAdvisor`, a default advisor of the shared `ChatClient`; streamed replies
are logged once, aggregated.

## Prompt evaluation

Only the user runs the live evaluation manually. The task reads `OPENAI_API_KEY` from the environment, falling back
to the `OPENAI_API_KEY` assignment in the repository's `infra/.env`. The same configured chat model generates and
judges the outputs in separate requests, with independent judge settings. Fixtures are synthetic. The task requires
no note service, Postgres, or Docker. Live evaluation is blocked in CI and kept outside regular build and test tasks.

```bash
./gradlew :note:promptEval
```

The default run compares the Chat Completions control with Responses, evaluating the initial chat and new-summary
corpus three times per variant. The default run and `responses` mode use the ordinary chat prompt with notes search and
web search disabled. The Chat Completions contract is based on `40af25c`. The variants for a later prompt or
settings change can use the same Responses endpoint on their respective base and candidate revisions. Run this
command from each revision and use the explicit comparison shown below. Set `PROMPT_EVAL_DIR` to the same absolute
directory if the revisions are checked out in different directories.

```bash
./gradlew :note:promptEval --args='responses'
./gradlew :note:promptEvalHistory --args='compare BASE_RUN CANDIDATE_RUN'
./gradlew :note:promptEvalHistory --args='link-pr CANDIDATE_RUN https://github.com/sokolov-r-u/uliss/pull/NUMBER'
```

For a focused run on Responses, select `chat` (single-turn and dialogue) or `summary`:

```bash
./gradlew :note:promptEval --args='chat --description="Chat baseline"'
./gradlew :note:promptEval --args='summary'
```

Chat replies in the application and eval use `note.assistant.temperature` from `application.yaml`. The shipped
value is `1.0`. Change it in YAML and rerun the same command to experiment. A numeric value from 0 to 2 and
chat reasoning effort `none` are required. Summary generation and the judge have separate settings.

The default is three repetitions and up to two independent cases at once. In `chat`, `summary`, and `responses`
modes, override these with `--repeats=N` and `--parallelism=N` when needed. Each dialogue stays sequential. The eval runner calls the provider
directly and reuses the service's prompts and selected configuration. Keep its synthetic scenarios and
provider-request tests aligned when the product's inputs, tools, or options change.

Open `.local/prompt-eval/index.html` in a browser to browse the latest runs. The index shows the date, optional
description, scope, overall candidate score, and completion status. Each run has its own HTML report with settings,
answers and grading evidence, alongside Markdown, CSV, and JSON. Rebuild HTML for older saved runs offline:

```bash
./gradlew :note:promptEvalHistory --args='html'
```

Use the run IDs printed by the task. The local index is `.local/prompt-eval/index.md`. Each run preserves a Markdown
report, CSV grades and JSON details with its source revision, settings, replies, evidence, and available timings and
tokens. The report compares with the latest compatible run in the same series. Explicit comparison and PR linking
read saved results. A change to the model also changes the judge, so review those reports separately. Run the
normal `test`, `integrationTest`, and `build` tasks without a model key.

`./gradlew :note:promptEval --args='web-search'` uses a separate synthetic corpus with fixed web evidence.
It exercises searches, explicit uncertainty and follow-up citation reuse with no live web lookups. The model
generation and judging are still live. The report lists tool requests, and local JSON includes each request and
its fixture response. The standard corpus and judge rubric remain suitable for the base-to-candidate comparison.

## Chat and summary APIs

`ChatController` exposes atomic initial-chat streaming, chat listing, message history, idempotent
streamed replies, turn cancellation, and summary requests under `/note/chats`. Stream events are `activity`, `append`,
`pending`, `done`, `error`, and, in a new chat's first turn only, `title`. `append` data is JSON `{"text": "..."}`, because SSE strips a leading space from raw
`data:` lines; the others carry plain text (activity name, retry delay, terminal status, empty). `activity` is
`SEARCHING_NOTES` or `SEARCHING_WEB` when the corresponding search starts and `THINKING` when it ends; a replayed
turn sends none. `ChatService` performs chat lookups using both
chat ID and authenticated user
ID, so missing and foreign chats are indistinguishable.

`GET /note/chats` returns a keyset page `{items, nextCursor}` of `ChatResponse` by last activity (`updated_at DESC,
id DESC`); `GET /note/chats/{chatId}` returns one `ChatResponse`. Both carry `noteCount`, the number of linked notes
(one grouped count query per page). `PATCH /note/chats/{chatId}` with `{"title"}` renames the chat: the title is
trimmed, inner whitespace runs collapse to one space, and 1–50 code points are required, otherwise `400` (no
truncation). `DELETE /note/chats/{chatId}` returns `204`, or `409` while a turn is generating under a live lease; an
expired lease does not block. Deletion cascades to turns, messages, summary requests, and note links; linked notes are
never deleted. Chats are listed by last activity (`updated_at`: a new message, a rename, or a new Summarize request).

`GET /note/chats/{chatId}/notes` returns the chat's linked notes as `NoteResponse`, newest first;
`GET /note/notes/{noteId}/chats` returns the chats a note was written from as `ChatResponse`, by last activity (empty
for a hand-written note or once its chats are deleted). Both are `404` for a missing or foreign chat or note.

`GET /note/chats/{chatId}/messages` uses backward keyset pagination over UUID v7 message IDs. The
latest page uses `limit=50` by default; callers may request 1 through 100 messages and pass the
exclusive `before=<messageId>` cursor returned by the previous response. The response contains
chronological `messages`, nullable `nextCursor`, and `hasMore`. The `(chat_id, id DESC)` index serves
this UI read path, while the existing creation-time index remains available for chronological
history reads.

Pagination applies only to the browser history endpoint. Chat generation loads the complete ordered
conversation; once the chat has a READY main note with a boundary, it sends the chat's notes and only the messages
after the boundary, with an overlap through it (see "Chat context through summary notes"). A new turn is refused
while the unsummarized tail is too long (see "Unsummarized tail limit"). Summary generation still loads every message through its immutable
boundary. Summary creation obtains that boundary through a separate ownership-checked latest-message
lookup rather than from a UI page.

`POST /note/chats` requires a client-generated UUID in `Idempotency-Key` but no
chat ID. In one transaction the backend generates the chat ID and title, persists the chat, reserves
the first turn, and saves its user message. `Chat-Id` and `Chat-Turn-Id` response headers expose the
two backend-generated identities. Both initial and subsequent stream responses include both headers.
The same user-scoped idempotency key recovers the same chat after a
lost response instead of creating a duplicate.

A new chat starts with its first-message title (`title_source = FIRST_MESSAGE`). After the creating transaction
commits, `ChatTitleService` asks the chat model once for a short title (`note.chat-title`: low reasoning and
verbosity, the first 2,000 code points of the message, no tools), in parallel with the reply and whether or not the
client still listens. The cleaned title (`TitleNormalizer.normalizeModelTitle`) is stored only while the title is still
`FIRST_MESSAGE` (a rename sets `USER` and always wins; the update leaves `updated_at` and `version` alone) and is then
sent as `title` with JSON `{"title": "..."}`. It may come before or after `done`/`error`: the stream stays open until it
comes or `note.chat-title.timeout` (10 s from the start of the title call) passes. A late, blank or failed title is dropped with a WARN naming the chat
only; the first-message title stays and no `title` is sent. A replayed key, later turns and retries never ask again.

`POST /note/chats/{chatId}/messages` handles subsequent turns and also requires a client-generated UUID in
`Idempotency-Key`.
The key identifies retries of one logical send within that chat. The backend generates a separate
durable turn UUID, echoes the client key, and returns the internal identity in `Chat-Turn-Id` for
history reconciliation and cancellation. A live duplicate returns `pending`; a terminal duplicate
returns `done` or `error` without replaying text fragments or calling the provider again. A stream whose attempt
lost its fence before finalization (canceled from another tab, or reclaimed by a newer attempt) ends with the
turn's current outcome: `error` with `CANCELED`, or `pending`; never `done`. A reply keeps generating after the
client disconnects; every stream opens with a `:keepalive` comment so `Chat-Turn-Id` arrives at once.

`POST /note/chats/{chatId}/turns/{turnId}/retry?messageId=` regenerates the chat's latest reply when it is `FAILED` or
`PARTIAL`, in the same turn: the failed reply is deleted, the user message stays, and the new reply streams with the
same events. A repeated retry (the reply is already replaced) replays the turn's outcome, a generating turn answers
`pending`, any other reply is `409 CHAT_REPLY_NOT_RETRYABLE`, and a summary still being written through the reply is
`409 SUMMARY_IN_PROGRESS`.

`POST /note/chats/{chatId}/summarize` does not call an AI provider on the request thread. In one
short transaction it creates a `GENERATING` note, links it to the chat, and publishes a
`NOTE_SUMMARY_REQUESTED` outbox event containing the immutable last-message boundary. It returns
`202 Accepted`, echoes `Idempotency-Key`, and returns the placeholder identity/status. An optional `constellationId`
(CREATE only, otherwise `400`) makes that constellation the new note's main place in the same transaction, so the
note lies in the branch while it is still `GENERATING` and keeps the place if generation fails. A missing or foreign
constellation is `404 CONSTELLATION_NOT_FOUND` and nothing is reserved. Instead of it (both at once are `400`), an
optional `parentNoteId` makes the new note a sub-note of that note in the same transaction; a missing or foreign
parent is `404 PARENT_NOTE_NOT_FOUND`. An optional `title` (CREATE only, otherwise `400`) names the new note: the
rename rule applies (whitespace collapsed, at most 50 code points, `400` over it before anything is reserved), a blank
one means none, and the placeholder carries it while `GENERATING`. An optional `icon` (CREATE only, otherwise `400`)
is the user's emoji for the new note: exactly one emoji grapheme (ZWJ sequences, skin tones, flags and keycaps count
as one), `400` otherwise, blank means none; the model never chooses one. A replayed key returns the original note with
its original place, title and icon, whatever the retry sends.

A chat has one main summary note and any number of notes branched from it. Its current note is the link marked
`chat_note.main` when that note is a `READY` `CHAT_SUMMARY` note; the main link's
`chat_note.summarized_through_message_id` is the chat's boundary, the last message its notes cover, and the latest message page
(`GET /messages` without `before`) returns it as `summary` (`{throughMessageId, noteId, noteTitle, noteIcon}`). A later summarize sends
`{"mode":"UPDATE","targetNoteId":...}`: the request is reserved without touching the note and publishes
`NOTE_SUMMARY_UPDATE_REQUESTED`. The update worker reads only the messages after the boundary, searches related notes
excluding the updated one, and asks for a `NoteAddendumDraft`; the backend appends it under a `## yyyy-MM-dd` (UTC)
heading, reindexes the note, and moves the boundary. Each request ends `APPLIED`, `NOTHING_NEW` (boundary moves, note
unchanged), or `FAILED`; at most one request per chat is `PENDING` (409 `SUMMARY_IN_PROGRESS`). `CREATE` with a
current note or `UPDATE` of a note that is not current is 409 `SUMMARY_NOTE_CONFLICT`.

`{"mode":"BRANCH","targetNoteId":<main note>}` writes the messages after the boundary into a new note instead; it
takes `constellationId` or `parentNoteId`, `title` and `icon` like `CREATE`, and the same `400`/`404`/`409` answers as
`UPDATE` and the place rules. The placeholder is linked to the chat without the `main` mark and
`NOTE_SUMMARY_BRANCH_REQUESTED` is published. The branch worker reads only the messages after the boundary, gives the
model the main note's text as already recorded (nothing, when it was deleted meanwhile), and completes the note like
a first summary; completing a branch moves the main link's boundary too, so the next `UPDATE` reads only later
messages. A branch that fails becomes `FAILED` and leaves the boundary. Deleting the main note drops the boundary with
its link: the chat has no current note again, and the next `CREATE` covers the whole chat.

The summary worker loads only messages through that boundary, builds a deterministic retrieval
query, embeds it, and performs exact cosine search only within the requesting user's chunks. The
current chat is authoritative; related notes are delimited as untrusted secondary context. Both the create and the
update prompt carry a `NOTE PLACE` block read when the worker runs: the full name path of every constellation of the
note's top note (main first) and its parent notes from the top down, or "none — the user has not applied any tags
yet". A note the user named gets `Note title (set by the user)` in the prompt and a `NoteBodyDraft` (no `title`) from
the same single call; its title is kept. A user icon adds `Note icon (set by the user)`, and the update prompt shows the
existing note as `Title: 🎷 Giant Steps`; the `NoteDraft` title rule forbids emoji, since the icon is shown apart. Otherwise one
non-streaming structured-output call (`.call().entity(NoteDraft)`) returns the note `title`, a
Markdown `mainThought`, and `secondaryThoughts` without a fixed limit; field rules live in the `NoteDraft` JSON
schema descriptions. The schema is sent as a provider-native constraint (`useProviderStructuredOutput()`,
OpenAI strict mode), so every field is marked required and nullable in the schema. The worker joins them into Markdown
`content` (main thought, then every secondary thought as a bulleted list). A missing or blank main thought fails the attempt; a
blank or missing title falls back to the first non-blank content line, normalized by
`TitleNormalizer` (50 code points). Success atomically stores both fields,
changes the note to `READY`, and publishes `NOTE_INDEX_REQUESTED`. The final configured failure changes a
still-generating note to `FAILED` in
the same transaction that terminally fails the outbox event.
If the chat was deleted after the request, the worker fails the note at once through the same terminal-failure
handler instead of spending retries.

`POST /note/notes/{noteId}/resummarize` ("Summarize again", behind the `note-resummarize` feature flag: `404` while
it is off for the user) requires `Idempotency-Key` and rewrites a `READY` `CHAT_SUMMARY` note from its whole chat
through the latest message. It returns `202` with the note (`updating: true`); the old text stays until the new one
replaces it in one transaction with the boundary, and the note is indexed at once. The worker sends the create prompt
with the note's title and icon as the user's (`NoteBodyDraft`) and related notes without the note itself. Title, icon,
constellations, parent and sub-notes do not change. A hand-written note or one whose chat was deleted is
`409 NOTE_NOT_RESUMMARIZABLE`, another status `409 NOTE_NOT_READY`, a pending request of the chat
`409 SUMMARY_IN_PROGRESS`, a key used for another note `409 IDEMPOTENCY_KEY_REUSED`. A failure, or text over the
editable limit, keeps the old text and ends the request `FAILED`.

## Notes search in chat replies

Chat replies can draw on the user's notes. `AssistantService` registers a per-turn `NotesSearchTool` (`searchNotes`)
on the provider request, and the system prompt tells the model to search when a reply depends on the user's tastes,
experiences, or earlier thoughts. Spring AI's tool-calling loop runs the search and calls the model again with the
results. The model chooses only the query: `ChatFacade` binds the search to the authenticated user and leaves out the
chat's current summary note. Results are note fragments with the note title and creation date, delimited as
untrusted data. `note.assistant.notes-search` sets `top-k` (5), `min-similarity` (0.30), and `max-calls-per-turn` (3,
blank queries included). A blank query, a failed search, or the first call over the limit returns a short text to the
model. Because every call costs a model round trip and Spring AI's tool loop has no cap of its own, the next call over
the limit ends the turn, and so does a search whose turn has lost its lease (`NotesSearchAbortedException`, a checked
exception that Spring AI rethrows). Every tool result that can start another model round renews the lease.
The default lease is 343.2 seconds and budgets one embedding call, one Responses round, their SDK retries and up to
eight seconds of backoff per retry, with the turn's safety factor. Note-search results are not persisted with the reply.

## Public web search in chat replies

Both message endpoints accept the optional `webSearchRequested` boolean, defaulting to false. The server stores it
on the turn and reuses it on retries. The model may call the tool when the saved choice is enabled or the turn owner's
`chat-web-search` feature flag evaluates to true.

`searchWeb` sends a short public search phrase through a separate OpenAI Responses model using hosted web search.
Each generation attempt can make one external search with a 15-second timeout and no SDK retries. The lease covers
one Responses round and the longer of an embedding call or the web-search timeout. The server resolves in-text
citations against the sources returned by the provider.

A successful attempt can store a bounded excerpt and its sources on the chat turn. Chat replies receive this
evidence alongside the turn's messages while they are inside the history window. API message history and
summarization receive the ordinary messages. The unsummarized tail budget includes the web context sent to chat.

## Chat context through summary notes

While the chat's main note is READY with a boundary and at least one READY `CHAT_SUMMARY` note of the chat has text,
a turn sends, after the system prompt and the user's background, one system message with those notes (the main note
first, then branches by creation, each with its title), then up to `note.assistant.context.overlap-messages` (6)
messages through the boundary within `overlap-max-chars` (8000) characters, then every later message. Summary notes
hold only the user's thoughts, so the overlap keeps the model's last replies. The current turn's question is always
sent. Otherwise, and when the boundary is not among the messages (logged as WARN), the whole history goes. A retry
reads the notes after its boundary moved before the replaced reply. Each turn logs
`chat=<id> context boundary=<yes|no> notes= noteChars= overlap= tail= skipped=` (counts only), next to the existing
`usage prompt= cached=` line. The notes search tool leaves out every note of the chat.

## Unsummarized tail limit

The tail is the chat's messages after the READY main note's boundary, or all of them without one; its size is the sum
of their characters (user and assistant), computed by a query, never stored. `note.assistant.tail` sets `soft-chars`
(40 000; the UI suggests Summarize), `hard-chars` (60 000) and `summary-input-chars` (80 000), overridable by
`NOTE_TAIL_SOFT_CHARS`, `NOTE_TAIL_HARD_CHARS` and `NOTE_TAIL_SUMMARY_INPUT_CHARS`. A new turn whose message would take a
non-empty tail past `hard-chars` is refused with `409 CHAT_TAIL_LIMIT` before it is reserved (INFO
`chat= tail limit chars= message= hard=`); replays, reclaims and retries pass, and a reply already generating
finishes. The latest message page carries `tail {chars, softChars, hardChars, summaryInputChars, summarizing}`.

A Summarize (first, update or branch) of more than `summary-input-chars` of chat messages runs as a chain: the request
covers whole turns from the start of the tail while they fit, and its event keeps the chat's latest message as
`targetMessageId`. Each written step queues an update of the same note by the next chunk in its own transaction
(`chat= summary chunk through= target=`), until the target; a branch's steps also move the main note's boundary. A
failed step ends the chain, keeping what was written; the next Summarize continues from the boundary. "Summarize
again" is not limited.

## User profile

Every chat reply also gets the user profile: one Markdown document about the user (who they are, tastes, views,
projects, recurring themes) that the model compiles from their notes. `AssistantService` sends it as a system message
ahead of the history, delimited as untrusted data; `ChatFacade` reads it through `UserProfileService`. Without a
profile the request is unchanged. The summary prompts (create, update, resummarize) get it too, as background that
never goes into the note. `GET /note/profile` returns the caller's `{content, updatedAt, rebuild, about, rules,
applyingRules, rulesFailed}`; the texts are null until the first refresh (a profile row may exist without text). Nobody
edits the profile by hand.

**About me and rules.** The user writes about themselves and sets rules for the profile (`note.user_profile_input`):
`PUT /note/profile/about {about}` (up to 2,000 characters, trimmed, blank clears it) and `PUT /note/profile/rules
{rules}` (the whole list, up to 20 rules of 1–300 characters, trimmed); both answer with the `GET` body and `400` over
the limits. The description goes to the chat (an `<about_user>` block in the profile's system message, also without a
profile), to the summary prompts as background, and to every profile prompt as reliable facts the profile neither
contradicts nor repeats; saving it does not rewrite the profile. The rules go only to the profile prompts, numbered,
over the default writing rules. Changed rules get a new `rules_version` and queue a refresh at once, also beside a
running one, which may have checked the rules already (the version checks keep one result). The profile and a rebuild draft keep the version they were written
under; with no notes left to read, a profile text behind the rules is brought in line with them in one call (the
conform prompt; compact when too long), keeping its mark. A rebuild applies the current rules to its next batches and
the profile is brought in line after it if they moved on. Bringing in line that fails for good is remembered
(`rules_failed_version`, `rulesFailed` in the API) and retried by the nightly run, which queues every profile text
behind the rules.

The profile reads notes in `(updated_at, id)` order and keeps the last one it read (`note.user_profile`,
`notes_through_at`/`notes_through_id`). `UserProfileRefreshScheduler` runs on `note.profile.refresh-cron` (03:00 UTC;
`NOTE_PROFILE_REFRESH_CRON` overrides it, `"-"` disables it) and queues a `USER_PROFILE_REFRESH_REQUESTED` event,
deduplicated per user, for every user with a `READY` note after that mark. Notes changed in the last
`note.profile.settle-delay` (5 minutes) wait for the next run, so a commit with an older `updated_at` is not skipped.
The handler reads one batch (up to `batch-max-notes` notes and `batch-max-chars` characters; an oversized note is cut),
asks the model to build the profile (no profile yet) or to merge the batch into it, compacts the result when it is over
`max-chars` (8,000) towards `compact-target-chars` (5,000), saves it with the new mark, and queues the next batch at
once while notes remain. A batch read from an older profile version is dropped. A blank model answer fails the event,
so the batch is read again. Renames and icon changes move `updated_at` too, so such a note is read again.

A batch that fails for good (all outbox attempts) is halved (`batch_shrink`) and tried again after
`note.profile.shrink-retry-delay` (1 hour; `NOTE_PROFILE_SHRINK_RETRY_DELAY`); a lone note gets one such delayed try,
and if it still fails it is skipped past the mark with an `error` log naming it, so one note the model cannot read
never stops the profile. Halving narrows the batch but never cuts a long note shorter than the full budget would.

**Full rebuild.** A rebuild reads every note from the first into a draft (`note.user_profile_rebuild`) with the same
prompts; the live profile stays in use until the last batch, then the draft replaces it (an empty draft leaves no
text). While one runs, refresh events continue it instead of updating the profile. `POST /note/profile/rebuild` starts
one for the caller: `202` with the rebuild state, `409 PROFILE_REBUILD_RUNNING`, `409 PROFILE_NOTHING_TO_REBUILD` (no
profile text and no `READY` note), or `429 PROFILE_REBUILD_LIMIT` with `details.availableAt` after
`note.profile.rebuild-limit` (2) user rebuilds within `rebuild-window` (30 days). Deleting a note created no later than
the mark of the profile (or of a running draft) stamps `last_deletion_at` in the same transaction; the nightly run
starts a `DELETIONS` rebuild for a stamped profile whose last finished rebuild is older than
`note.profile.deletion-rebuild-interval` (30 days; `NOTE_PROFILE_DELETION_REBUILD_INTERVAL`), and queues a running
rebuild again in case its event was lost. The nightly run leaves alone a user whose refresh event already waits or
runs (a halved batch keeps its delay; no second event reads the same batch); the last batch of the live profile
queues a rebuild that started meanwhile, and a rebuild is finished only when its own draft has nothing left to read.
A finished rebuild clears a stamp made before it started and the batch shrink.

## Note API and status delivery

- `GET /note/notes` returns a keyset page `{items, nextCursor, total, allTotal}` of the authenticated user's notes by
  last change (`updated_at DESC, id DESC`); `total` counts the listed notes, `allTotal` all their notes. A move under
  another note or a constellation change does not touch `updated_at`.
- Repeated `constellationId=<uuid>` (up to 50, else `400`) filters the list to the notes of those constellations and
  of all their sub-constellations, plus every sub-note of those notes, each note once (one recursive query in
  `NoteListStore`). An id that is missing or another user's adds nothing; without the parameter the list is unfiltered
  and `allTotal` equals `total`.
- Pinned notes are never in those pages: `GET /note/notes/pinned` lists them, last pinned first, and takes the same
  `constellationId` filter; `total` and `allTotal` count them.
- Both list endpoints take `cursor` (the opaque `nextCursor` of the previous page) and `limit` (default 30, 1..100); a
  broken cursor or a limit out of range is `400`.
- `GET /note/notes/{noteId}` returns the ownership-filtered persisted note.
- `GET /note/notes/{noteId}/status/stream` immediately emits `event: status`, emits only persisted
  status changes, and closes on `READY` or `FAILED`; a `READY` note with a running summary update (`updating: true`)
  stays open until the update finishes. A `:keepalive` comment every 15 s keeps proxies from cutting
  a quiet stream; the stream closes after 10 minutes without a terminal status.
- `POST /note/notes` with `{"title", "content", "icon"}` and a client UUID in `Idempotency-Key` creates a hand-written
  note (`source = MANUAL`, `READY`, no parent, no constellation) under the same rules as `PUT` below and returns `201`
  with the note; its index is requested at once. A retry under the same key with the same normalized body returns the
  same note (`201`); another body returns `409 IDEMPOTENCY_KEY_REUSED` with `details.noteId` of the created note.
  A missing or non-UUID key is `400`.
- `PATCH /note/notes/{noteId}` with `{"title"}` renames a `READY` note (same title rule as chats; other statuses →
  `409`) and queues reindexing, because the indexed text includes the title.
- `PUT /note/notes/{noteId}` with `{"title", "content", "icon", "version"}` saves a user edit of a `READY` note: trailing
  whitespace is trimmed, content must be 1–100,000 characters and the title follows the rename rule (`400`
  otherwise). `icon` follows the summary rule; null, blank or absent removes it. `version` is the
  `NoteResponse.version` the edit started from; a newer stored version returns
  `409 NOTE_VERSION_CONFLICT`, a pending summary update `409 NOTE_UPDATING`, any other status `409 NOTE_NOT_READY`.
  A changed note is reindexed; an unchanged edit is a no-op that keeps the version.
- `POST /note/notes/{noteId}/ai-edit` with `{"instruction", "content"}` (1–1,000 and 1–30,000 characters, `400`
  otherwise) streams a model rewrite of `content`, the text as the editor holds it, as SSE `append` (`{"text"}`)
  events ending with `done`, or `error` (`FAILED`) when the provider fails. Nothing is saved; the client saves with
  `PUT`. A missing or foreign note is `404`, a pending summary update `409 NOTE_UPDATING`, any other status
  `409 NOTE_NOT_READY`, all before the stream opens. Closing the connection cancels the provider call. Options:
  `note.ai-edit.reasoning-effort` / `verbosity`.
- `DELETE /note/notes/{noteId}` returns `204` and deletes a note in any status with its RAG chunks, chat links, and
  summary request; chats remain. A note with sub-notes needs `?subNotes=KEEP|DELETE` (`409 NOTE_HAS_SUB_NOTES`
  without it): `KEEP` moves its direct sub-notes to its parent, or makes them top notes with a copy of its
  constellations (main and joining times included); `DELETE` deletes the whole subtree the same way.

Note JSON contains `id`, `source`, `status`, nullable `title`, nullable `icon`, nullable `content`, `createdAt`,
`updatedAt`, nullable `parentNoteId`, and `updating` (a `READY` note whose summary update is still running); status events also carry `updating`. Notes created before stored titles keep a null `title`.
Missing and foreign note IDs both return 404. SSE contains status only; clients fetch note JSON
after `READY` without `updating`. Status delivery currently polls PostgreSQL once per second per open connection on a
bounded scheduler; scaling alternatives are recorded in `docs/TECH_DEBT.md`.

## Constellation API

The user's tree of constellations (`ConstellationService`); every change takes a per-user advisory lock.

- `GET /note/constellations` returns the whole tree as a flat list of `{id, parentId, name, hue, lightness,
  noteCount, ownNoteCount}`; the client builds the tree. `hue` is the root's (0–359), `lightness` is `BASE` for a root
  and `DEEP | BASE | LIGHT | PALE` for a sub-constellation. `noteCount` counts distinct notes of the subtree (a note in
  Jazz and Miles counts once in Music), `ownNoteCount` the notes of the node itself.
- `POST /note/constellations` with `{name, parentId?}` returns `201`. A new root takes the palette tone least used by
  the user's roots; a new sub-constellation is `LIGHT` right under a root and `PALE` deeper.
- `PATCH /note/constellations/{id}` with `{name?, hue?, lightness?}`: `hue` only for a root, `lightness` only for a
  sub-constellation, at least one field, otherwise `400`.
- `POST /note/constellations/{id}/move` with `{parentId}` (null makes a root) moves the whole branch. A root moved
  under another node drops its hue and takes the default lightness of its depth; a sub-constellation made a root keeps
  its inherited hue.
- `GET /note/constellations/{id}/notes` returns the notes of the constellation itself as `NoteResponse`, newest first.
- `GET /note/constellations/{id}/deletion` returns `{notesToMove}`: the notes placed only inside the branch.
- `DELETE /note/constellations/{id}?moveTo=<id>` returns `204` and deletes the branch with its sub-constellations in one
  transaction. Notes are never deleted: a note with places outside the branch loses only those inside it (promoting a
  new main if needed); a note placed only inside moves to `moveTo` as its main place, or without `moveTo` is left
  without a constellation. A `moveTo` inside the branch is `400`, a missing or foreign one `404`.

Notes belong to constellations through `note_constellation` (`NotePlacementService`, under the same per-user lock):

- `GET /note/notes/{noteId}/constellations` returns `[{constellationId, main}]`, main first, then by joining time.
- `POST /note/notes/{noteId}/constellations` with `{constellationId}` adds a membership; the first one is main, an
  existing one is unchanged.
- `PUT /note/notes/{noteId}/constellations/main` with `{constellationId, replace}` makes the constellation main
  (joining it if needed); `replace: true` drops the previous main, `false` keeps it as a secondary membership.
- `DELETE /note/notes/{noteId}/constellations/{constellationId}` removes a membership; a removed main promotes the
  oldest remaining one.
- A note has at most one place on each root-to-leaf line: adding or making main a constellation above or below an
  existing place replaces that place (its main flag passes on). Moving a branch so that two places of a note share a
  line keeps the deeper one; a lost main passes to the oldest remaining descendant place.
- All three changes return the new list. A note with a parent note inherits its place:
  `409 NOTE_PLACE_INHERITED`. A missing or foreign note is `404`, a missing or foreign constellation
  `404 CONSTELLATION_NOT_FOUND`.
- `GET /note/notes/without-constellation` returns top notes with no constellation together with all their sub-notes,
  newest first.

Sub-notes (`NoteHierarchyService`, under the same per-user lock): a note has either constellations of its own or a
parent note (`parentNoteId`), at any depth; it lives where its top note lives, so tree counts and "Notes here"
(`GET /note/constellations/{id}/notes` returns the node's notes with all their sub-notes) include sub-notes, and a
client nests them by `parentNoteId`.

- `PUT /note/notes/{noteId}/parent` with `{parentNoteId}` moves the note under that note and drops its own
  constellations; its sub-notes follow. Under itself or one of its descendants is `409 NOTE_MOVE_CYCLE`, a missing or
  foreign parent `404 PARENT_NOTE_NOT_FOUND`. Returns the note's place.
- `DELETE /note/notes/{noteId}/parent?moveTo=<constellationId>` moves a sub-note out: `moveTo` becomes its only, main
  constellation; without it the note has no place. A top note is left as it is. Returns the place.
- `GET /note/notes/{noteId}/place` returns `{ancestors: [{id, title, icon}], constellations: [{constellationId, main}]}`:
  parent notes from the top one down and the top note's constellations, main first.
- `GET /note/notes/{noteId}/sub-notes` returns the direct sub-notes as `NoteResponse`, newest first.
- `GET /note/notes/search?q=<text>&exclude=<noteId>` returns up to 20 titled notes whose title contains `q` regardless
  of case (prefix matches first, then the newest), without `exclude` and its sub-notes, each as
  `{id, title, icon, ancestors, constellationId}` with the main constellation of its top note.

Names are trimmed with whitespace runs collapsed, 1–40 code points (`400` otherwise), unique regardless of case among
roots and among siblings (`409 CONSTELLATION_NAME_TAKEN`). A move into the own branch is
`409 CONSTELLATION_MOVE_CYCLE`. A missing or foreign constellation or parent is `404`.

## Sky API

`GET /note/sky` (`SkyService`) returns everything the sky draws in one read-only, repeatable-read snapshot:
`{constellations, notes}`. `constellations` is the same flat tree as `GET /note/constellations`. `notes` are the stars,
oldest first, without their text: `{id, title, icon, parentNoteId, createdAt, memberships: [{constellationId, main}]}`. A star
is a `READY` note with a title. `parentNoteId` is the nearest ancestor that is itself a star; a star without one
carries its top note's memberships, main first, and every other star has none (it lives where its parent lives).

## Speech API

- `GET /note/speech/settings` returns `{"maxDurationSeconds"}` from `note.speech.max-duration` (default 5 minutes);
  the browser stops a recording there. The server cannot check the length, because it never decodes audio.
- `POST /note/speech/transcriptions`, `multipart/form-data` with one `audio` part, returns `{"text"}` (trimmed, empty
  for silence). The part's type must be `audio/webm`, `audio/ogg` or `audio/mp4` (codec parameters allowed) and its
  first bytes the same container's signature, otherwise `400 UNSUPPORTED_AUDIO`; a missing part is the same refusal.
  Over `note.speech.max-file-size` (10 MB) → `413 AUDIO_TOO_LARGE`; a body over the multipart backstop (11 MB) is
  refused by Spring with `413` before the controller. Both size and emptiness are checked from the part's length,
  before its bytes are read into memory. At most `note.speech.max-concurrent` (4) recordings are transcribed at once
  per instance; one more is `429 TOO_MANY_TRANSCRIPTIONS`, not queued. A provider failure is
  `502 TRANSCRIPTION_FAILED`; for both the client keeps the recording and offers a manual retry. Audio is not stored
  or logged.

## Outbox and RAG storage

The poller claims due work with `FOR UPDATE SKIP LOCKED`, runs each event independently on Boot's
virtual-thread task executor, and keeps embedding, retrieval, and LLM calls outside database
transactions. Current defaults are four concurrent events, three outbox attempts, exponential
backoff with ±20% jitter, and a visibility lease derived from provider timeouts with a safety factor (summary lease ≈ 5.7
minutes, kept within 6 by a test of the shipped `application.yaml`).

RAG chunks live in the domain-owned `note.rag_chunks` table. `user_id` and `note_id` are typed
columns with an ownership-preserving composite foreign key; they are not authorization metadata in
generic JSON. Spring AI still owns token splitting and embedding/batching. `JdbcRagChunkStore`
performs replacement and ownership-filtered exact cosine retrieval. Every chunk of a note starts with a header of its
place and title (`Constellations: Music / Jazz; Films`, `Parent notes: "Coltrane"`, `Title: 🎷 Giant Steps` with the
note's icon; parent notes are named by title only; lines without data are left out), read when the index event runs, so the place shapes every chunk's embedding; the header counts toward
`note.rag.chunk-size`. `READY` means the note is readable; its follow-up indexing event may still be pending.

A new summary note is indexed at once (`NOTE_INDEX_REQUESTED` without a key). Every later change reindexes a `READY`
note no earlier than `note.rag.reindex-delay` (default `1h`) after its last change: `OutboxService.publishDebounced`
keeps one `PENDING` event per `dedup_key` `NOTE_INDEX_REQUESTED:<noteId>` and moves its `next_attempt_at`. A change
while the event is running queues another one. What reindexes which notes:

- edit of the content or the icon: the note; edit of the title or a rename: the note and its sub-notes (their parent
  chain);
- an applied summary update: the note;
- adding, changing the main of, or removing a place; moving under a note or out: the note and its sub-notes;
- deleting a note but keeping its sub-notes: those sub-notes and theirs;
- renaming, moving, or deleting (notes moved or left without a place) a constellation: the notes placed in its branch
  and their sub-notes. A colour change reindexes nothing.

Old notes get the place header on their next reindex; there is no backfill.

The application context can start without provider keys, but provider-backed calls will fail;
background summary/index work then follows the outbox retry policy. Starting the application or
making provider calls requires explicit permission under repository rules.

Outbox retention and scalable status delivery are tracked in `docs/TECH_DEBT.md`.

```bash
./gradlew :note:test
./gradlew :note:integrationTest
```
