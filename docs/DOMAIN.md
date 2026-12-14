# Product rules

See the [glossary](../GLOSSARY.md) for terms and [architecture](ARCHITECTURE.md) for implementation boundaries.

## Places and notes

- The user's constellations form a tree of arbitrary depth. A root constellation supplies the hue for its
  descendants, which can choose a lightness step.
- A top-level note may be unplaced or belong to one or more constellations, with exactly one main constellation
  when placed. Memberships can be on different lines of the tree. A note cannot belong to both an ancestor
  constellation and one of its descendants.
- A sub-note belongs to a parent note and inherits its placement from the top note of that hierarchy. It has no
  constellation memberships of its own.
- The user can choose a place when creating a note from a chat or leave it unplaced, and can manage placement
  from the note. Adding a membership on the same line of the tree replaces the existing membership on that line.
- Deleting a constellation branch preserves its notes. Notes with remaining memberships stay there, with a new
  main constellation selected if necessary. Notes placed only in the deleted branch can move to a chosen
  constellation outside it or become unplaced.

The [earlier placement decisions](https://github.com/sokolov-r-u/uliss/blob/70a67f5dfc19c7c1b48b360f102115d7bd3f4cb0/docs/DOMAIN.md#2026-10-18--a-note-lives-in-several-constellations-one-of-them-main)
record the move from one place to multiple memberships. See the [note-service decisions](../module/note/note-app/DECISIONS.md)
for tree and hierarchy invariants. [Planning](planning/ROADMAP.md) covers future place suggestions and the Updates feed.

## Chats and notes

- The first successful Summarize creates the chat's main note. Update adds new material to that note when there is any. The user can instead save
  the unsummarized messages as a branched note with its own name and placement. The dialog defaults to nesting
  the branch under the main note, and the user can choose another placement.
- A successful Update or branch advances the shared summary boundary, so messages already saved in a branch are
  excluded from the next ordinary Update. A branch keeps its own identity even if it is moved out of the main
  note's hierarchy. Deleting the main note clears the boundary, and the next Summarize starts from the whole chat.
- After the first summary, assistant context includes the chat's saved notes with the user's current edits,
  recent assistant replies from before the boundary, and messages after it. Without a main summary, the assistant
  reads the unsummarized conversation within its context limits. Related-note retrieval excludes the chat's own notes.

### Unsaved chat messages

The unsummarized part of a chat has a configurable size limit. By default the UI suggests Summarize at
40,000 characters, and a new message that would take a non-empty tail past 60,000 characters is refused.
The unsent text is kept. Long summaries process the chat in chunks. If a later chunk fails, the saved work
is retained and the next Summarize continues from the saved boundary.

## Sky

The Sky shows the user, constellations and notes. A star represents a ready note with a title. Its place follows the note hierarchy,
and the main constellation supplies the primary colour for a placed note. The view shows structural relationships. Links between related notes are tracked
in [planning](planning/ROADMAP.md#5-links-between-notes).

## Registration

Registration is handled on the auth server. Invitation-only registration and user invitations are planned in
[abuse and cost protection](planning/ROADMAP.md#10-abuse-and-cost-protection).
