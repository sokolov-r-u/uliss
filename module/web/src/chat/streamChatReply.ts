/**
 * Drives the streaming reply endpoints (`POST /note/chats`, `POST /note/chats/{id}/messages` and
 * `POST /note/chats/{id}/turns/{turnId}/retry`). Native
 * `EventSource` can't send the Bearer header, so this goes through `authFetch` + `response.body`
 * fed into the generic `parseSseStream` (see lib/sse.ts). `AuthRequiredError`/`AbortError` (from
 * `opts.signal`) propagate to the caller unchanged — this module only interprets the SSE protocol.
 */
import {authFetch} from '../auth/apiClient'
import {segment} from '../lib/apiHelpers'
import {parseSseStream, type SseEvent} from '../lib/sse'

export type StreamOutcome = 'done' | 'error' | 'pending'

const CHAT_ACTIVITIES = ['THINKING', 'SEARCHING_NOTES', 'SEARCHING_WEB'] as const

/** What the assistant is doing while its reply streams (`activity` event). */
export type ChatActivity = typeof CHAT_ACTIVITIES[number]

function isChatActivity(value: string): value is ChatActivity {
    return CHAT_ACTIVITIES.some(activity => activity === value)
}

type StreamOptions = {
    onAppendText: (text: string) => void
    onTurnId: (turnId: string) => void
    /** Unknown activity values (from a newer note-service) are ignored. */
    onActivity?: (activity: ChatActivity) => void
    /** `pending` data: milliseconds until the generating request's lease ends. */
    onPending?: (retryAfterMs: number) => void
    signal?: AbortSignal
    webSearchRequested?: boolean
}

export class ChatStreamHttpError extends Error {
    /** `code` is the server's error code when the body has one, e.g. `CHAT_TAIL_LIMIT`. */
    constructor(public readonly status: number, public readonly code?: string) {
        super(`chat stream request failed (${status})`)
        this.name = 'ChatStreamHttpError'
    }
}

export async function streamAssistantReply(
    chatId: string,
    content: string,
    idempotencyKey: string,
    opts: StreamOptions,
): Promise<StreamOutcome> {
    return streamReply(`/note/chats/${segment(chatId)}/messages`, {content, idempotencyKey, webSearchRequested: opts.webSearchRequested}, opts)
}

/** Regenerates the failed or interrupted reply [messageId] of turn [turnId] in place; the same events follow. */
export async function streamRetriedReply(
    chatId: string,
    turnId: string,
    messageId: string,
    opts: StreamOptions,
): Promise<StreamOutcome> {
    const query = new URLSearchParams({messageId})
    return streamReply(`/note/chats/${segment(chatId)}/turns/${segment(turnId)}/retry?${query}`, {}, opts)
}

type InitialStreamOptions = StreamOptions & {
    onChatId: (chatId: string) => void
    /**
     * `title` event: the chat's generated title, already stored. It may come after `done`/`error`: the rest of the
     * stream is then read on its own, past `signal` (the server ends it within its title timeout), so the title still
     * lands when the screen has moved on.
     */
    onTitle?: (title: string) => void
}

export async function streamInitialAssistantReply(
    content: string,
    idempotencyKey: string,
    opts: InitialStreamOptions,
): Promise<StreamOutcome> {
    return streamReply('/note/chats', {content, idempotencyKey, webSearchRequested: opts.webSearchRequested}, opts)
}

/** `title` data is `{"title": "..."}`; anything else is ignored. */
function titleOf(data: string): string | null {
    try {
        const value: unknown = JSON.parse(data)
        if (typeof value === 'object' && value !== null && typeof (value as { title?: unknown }).title === 'string') {
            return (value as { title: string }).title
        }
    } catch {
        // not JSON: ignored
    }
    return null
}

/** Reads the stream after its terminal event for a late `title`; a broken tail just ends. */
async function readTail(events: AsyncIterator<SseEvent>, onTitle: (title: string) => void) {
    try {
        while (true) {
            const next = await events.next()
            if (next.done) return
            if (next.value.event === 'title') {
                const title = titleOf(next.value.data)
                if (title !== null) onTitle(title)
            }
        }
    } catch {
        // the connection dropped: the stored title shows on the next refresh
    }
}

/**
 * `append` data is `{"text": "..."}`: SSE strips one leading space from every `data:` line, which would glue
 * words together. Plain text is still accepted while a not-yet-updated note-service is rolled out.
 */
function appendText(data: string): string {
    if (!data.startsWith('{')) return data
    try {
        const value: unknown = JSON.parse(data)
        if (typeof value === 'object' && value !== null && typeof (value as { text?: unknown }).text === 'string') {
            return (value as { text: string }).text
        }
    } catch {
        // not JSON: a plain-text chunk that happens to start with '{'
    }
    return data
}

/** A send carries its text and key; a retry has neither. */
async function streamReply(
    path: string,
    send: { content?: string, idempotencyKey?: string, webSearchRequested?: boolean },
    opts: StreamOptions & Partial<Pick<InitialStreamOptions, 'onChatId' | 'onTitle'>>,
): Promise<StreamOutcome> {
    // `Accept: text/event-stream` — the handler's `produces` is SSE-only, and `authFetch`
    // otherwise defaults to `application/json`, which Spring's content negotiation 406s on.
    const headers: Record<string, string> = {'Accept': 'text/event-stream'}
    if (send.content !== undefined) headers['Content-Type'] = 'application/json'
    if (send.idempotencyKey !== undefined) headers['Idempotency-Key'] = send.idempotencyKey
    // An initial stream's connection follows `opts.signal` only until the terminal event: a stream that may still
    // carry a `title` then detaches from it, so the screen's abort no longer cuts the tail.
    const connection = opts.onTitle ? new AbortController() : null
    const abortConnection = () => connection?.abort(opts.signal?.reason)
    if (connection) {
        if (opts.signal?.aborted) abortConnection()
        else opts.signal?.addEventListener('abort', abortConnection)
    }
    const signal = connection ? connection.signal : opts.signal
    let tail = false
    let events: AsyncGenerator<SseEvent> | null = null
    try {
        const res = await authFetch(path, {
            method: 'POST',
            headers,
            body: send.content === undefined ? undefined : JSON.stringify({
                content: send.content,
                webSearchRequested: send.webSearchRequested || undefined,
            }),
            signal,
        })
        if (!res.ok) throw new ChatStreamHttpError(res.status, await errorCode(res))
        let chatId: string | undefined
        if (opts.onChatId) {
            const responseChatId = res.headers.get('Chat-Id')
            if (!responseChatId) throw new Error('initial chat stream response is missing Chat-Id')
            chatId = responseChatId
        }
        const turnId = res.headers.get('Chat-Turn-Id')
        if (!turnId) throw new Error('chat stream response is missing Chat-Turn-Id')
        if (opts.onChatId && chatId) opts.onChatId(chatId)
        opts.onTurnId(turnId)
        if (opts.signal?.aborted) {
            await res.body?.cancel()
            throw new DOMException('The operation was aborted.', 'AbortError')
        }
        if (!res.body) return 'error'

        const stream = parseSseStream(res.body, signal)
        events = stream
        const finish = (outcome: StreamOutcome): StreamOutcome => {
            if (opts.onTitle) {
                tail = true
                opts.signal?.removeEventListener('abort', abortConnection)
                void readTail(stream, opts.onTitle)
            }
            return outcome
        }
        while (true) {
            const next = await stream.next()
            if (next.done) break
            const evt = next.value
            if (evt.event === 'append') opts.onAppendText(appendText(evt.data))
            else if (evt.event === 'activity') {
                if (isChatActivity(evt.data)) opts.onActivity?.(evt.data)
            }
            else if (evt.event === 'title') {
                const title = titleOf(evt.data)
                if (title !== null) opts.onTitle?.(title)
            }
            else if (evt.event === 'done') return finish('done')
            else if (evt.event === 'error') return finish('error')
            else if (evt.event === 'pending') {
                opts.onPending?.(Number(evt.data))
                return finish('pending')
            }
        }
        // Connection dropped without an explicit done/error terminal event.
        return 'error'
    } finally {
        if (!tail) {
            opts.signal?.removeEventListener('abort', abortConnection)
            // any exit but a detached tail (a terminal event, a throwing callback) closes the connection
            void events?.return(undefined)
        }
    }
}

async function errorCode(res: Response): Promise<string | undefined> {
    try {
        const body: unknown = await res.json()
        return typeof body === 'object' && body !== null && 'code' in body && typeof body.code === 'string'
            ? body.code
            : undefined
    } catch {
        return undefined
    }
}

export async function cancelChatTurn(chatId: string, turnId: string, signal?: AbortSignal): Promise<void> {
    const res = await authFetch(`/note/chats/${segment(chatId)}/turns/${segment(turnId)}/cancel`, {method: 'POST', signal})
    if (!res.ok) throw new ChatStreamHttpError(res.status)
}
