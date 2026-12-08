import {act, fireEvent, render, screen, waitFor, within} from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import {describeError} from '../lib/apiHelpers'
import {Link, MemoryRouter, Route, Routes, useLocation} from 'react-router-dom'
import {beforeEach, describe, expect, it, vi} from 'vitest'
import {
    type ChatMessage,
    type ChatMessagePage,
    deleteChat,
    getChat,
    getMessages,
    notifyChatListChanged
} from './chatApi'
import {NoteApiError, requestChatSummary} from '../notes/noteApi'
import {
    cancelChatTurn,
    ChatStreamHttpError,
    streamAssistantReply,
    streamInitialAssistantReply,
    streamRetriedReply,
} from './streamChatReply'
import {clearSession} from '../auth/tokenStore'
import {ChatPage} from './ChatPage'
import {
    type Constellation,
    ConstellationApiError,
    createConstellation,
    getSky,
    listConstellations,
    type SkyStar,
} from '../constellations/constellationApi'

vi.mock('../lib/featureFlags', () => ({useFeatureFlag: () => false}))

vi.mock('./chatApi', () => ({
    getMessages: vi.fn(),
    getChat: vi.fn(),
    renameChat: vi.fn(),
    deleteChat: vi.fn(),
    listPinnedChats: vi.fn(() => Promise.resolve([])),
    pinChat: vi.fn(),
    unpinChat: vi.fn(),
    notifyChatListChanged: vi.fn(),
    subscribeToChatListChanges: vi.fn(() => () => undefined),
    ChatApiError: class ChatApiError extends Error {
        constructor(message: string, public readonly status: number) {
            super(message)
        }
    },
}))
vi.mock('emoji-picker-element/database.js', () => import('../test/emojiPickerFake').then((m) => m.databaseModule))
vi.mock('emoji-picker-element/picker.js', () => import('../test/emojiPickerFake').then((m) => m.pickerModule()))

vi.mock('./streamChatReply', () => ({
    streamAssistantReply: vi.fn(),
    streamInitialAssistantReply: vi.fn(),
    streamRetriedReply: vi.fn(),
    cancelChatTurn: vi.fn(),
    ChatStreamHttpError: class ChatStreamHttpError extends Error {
        constructor(public readonly status: number, public readonly code?: string) {
            super(`chat stream request failed (${status})`)
        }
    },
}))
vi.mock('../constellations/constellationApi', () => ({
    listConstellations: vi.fn(() => Promise.resolve([])),
    createConstellation: vi.fn(),
    getSky: vi.fn(() => Promise.resolve({constellations: [], notes: []})),
    ConstellationApiError: class ConstellationApiError extends Error {
        constructor(
            public readonly kind: string,
            message: string,
            public readonly status?: number,
            options?: ErrorOptions,
            public readonly code?: string,
        ) {
            super(message, options)
        }
    },
}))
vi.mock('../notes/noteApi', () => ({
    requestChatSummary: vi.fn(),
    notifyNotesChanged: vi.fn(),
    listChatNotes: vi.fn(() => Promise.resolve([])),
    listPinnedNotes: vi.fn(() => Promise.resolve([])),
    pinNote: vi.fn(),
    unpinNote: vi.fn(),
    subscribeToNotesChanges: vi.fn(() => () => undefined),
    NoteApiError: class NoteApiError extends Error {
        constructor(
            public readonly kind: string,
            message: string,
            public readonly status?: number,
            options?: ErrorOptions,
            public readonly code?: string,
        ) {
            super(message, options)
        }
    },
}))

const mockedGetMessages = vi.mocked(getMessages)
const mockedSummary = vi.mocked(requestChatSummary)
const mockedStream = vi.mocked(streamAssistantReply)
const mockedInitialStream = vi.mocked(streamInitialAssistantReply)
const mockedRetry = vi.mocked(streamRetriedReply)

function messagePage(
    messages: ChatMessage[],
    nextCursor: string | null = null,
    hasMore = false,
): ChatMessagePage {
    return {messages, nextCursor, hasMore}
}

/** The primary action of the open "Create a summary note?" dialog; the composer's chip has the same name. */
function summarizeInDialog() {
    return within(screen.getByRole('dialog', {name: 'Create a summary note?'})).getByRole('button', {name: 'Summarize'})
}

function renderPage() {
    return render(<MemoryRouter initialEntries={['/chats/chat-1']}><Link to="/chats">Leave chat</Link><Routes>
        <Route path="/chats/:chatId" element={<ChatPage/>}/>
        <Route path="/chats" element={<div data-testid="chats-route"/>}/>
    </Routes></MemoryRouter>)
}

function RoutePath() {
    return <output data-testid="route-path">{useLocation().pathname}</output>
}

function renderNewPage() {
    return render(<MemoryRouter initialEntries={['/chats/new']}>
        <RoutePath/>
        <Routes>
            <Route path="/chats/new" element={<ChatPage newChat/>}/>
            <Route path="/chats/:chatId" element={<ChatPage/>}/>
        </Routes>
    </MemoryRouter>)
}

describe('ChatPage summary flow', () => {
    beforeEach(() => {
        mockedGetMessages.mockReset()
        mockedSummary.mockReset()
        mockedStream.mockReset()
        mockedInitialStream.mockReset()
        mockedRetry.mockReset()
        vi.mocked(cancelChatTurn).mockReset().mockResolvedValue(undefined)
        vi.mocked(notifyChatListChanged).mockClear()
        vi.mocked(getChat).mockReset().mockResolvedValue({id: 'chat-1', title: 'Trip', noteCount: 0})
        vi.mocked(deleteChat).mockReset()
        sessionStorage.clear()
        localStorage.clear()
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
        ]))
        mockedSummary.mockResolvedValue({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
    })

    it('opens an unpersisted empty chat and creates it on the first send', async () => {
        const saved = messagePage([
            {id: 'u-new', turnId: 'turn-new', role: 'USER', status: 'COMPLETE', content: 'First question'},
            {id: 'a-new', turnId: 'turn-new', role: 'ASSISTANT', status: 'COMPLETE', content: 'First answer'},
        ])
        mockedGetMessages.mockResolvedValue(saved)
        mockedInitialStream.mockImplementation(async (content, _key, options) => {
            expect(content).toBe('First question')
            options.onChatId('chat-new')
            options.onTurnId('turn-new')
            return 'done'
        })

        renderNewPage()

        const input = await screen.findByRole('textbox', {name: 'Message'})
        expect(mockedInitialStream).not.toHaveBeenCalled()
        expect(mockedGetMessages).not.toHaveBeenCalled()

        await userEvent.type(input, 'First question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        await waitFor(() => expect(mockedInitialStream).toHaveBeenCalledOnce())
        expect(mockedStream).not.toHaveBeenCalled()
        expect(await screen.findByText('First answer')).toBeInTheDocument()
        expect(mockedGetMessages).toHaveBeenCalledWith(
            'chat-new',
            expect.objectContaining({signal: expect.anything()}),
        )        // The new chat (with its title) joins the chat lists once; finishing the turn does not refetch them again.
        expect(notifyChatListChanged).toHaveBeenCalledOnce()
    })

    it('shows the created chat in the header during the first reply and asks for a refresh when the title arrives', async () => {
        vi.mocked(getChat).mockResolvedValue({id: 'chat-new', title: 'Server title', noteCount: 0})
        let finish!: () => void
        let sendTitle!: () => void
        mockedInitialStream.mockImplementation(async (_content, _key, options) => {
            options.onChatId('chat-new')
            options.onTurnId('turn-new')
            sendTitle = () => options.onTitle?.('Trip planning')
            await new Promise<void>((resolve) => { finish = resolve })
            return 'done'
        })

        renderNewPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'First question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        // still on /chats/new and still generating: the header already names the created chat
        expect(await screen.findByRole('heading', {name: 'Server title'})).toBeInTheDocument()
        expect(screen.getByTestId('route-path')).toHaveTextContent('/chats/new')
        expect(getChat).toHaveBeenCalledWith('chat-new', expect.anything())

        vi.mocked(notifyChatListChanged).mockClear()
        act(() => sendTitle())
        expect(notifyChatListChanged).toHaveBeenCalledOnce()
        await act(async () => finish())
    })

    it('retries initial creation with the same key when the chat id header was lost', async () => {
        mockedInitialStream
            .mockRejectedValueOnce(new Error('connection lost'))
            .mockImplementationOnce(async (_content, _key, options) => {
                options.onChatId('chat-recovered')
                options.onTurnId('turn-recovered')
                return 'done'
            })
        mockedGetMessages.mockResolvedValue(messagePage([
            {
                id: 'u-recovered',
                turnId: 'turn-recovered',
                role: 'USER',
                status: 'COMPLETE',
                content: 'First question',
            },
            {
                id: 'a-recovered',
                turnId: 'turn-recovered',
                role: 'ASSISTANT',
                status: 'COMPLETE',
                content: 'Recovered answer',
            },
        ]))

        renderNewPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'First question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        await userEvent.click(await screen.findByRole('button', {name: 'Retry'}))
        await waitFor(() => expect(mockedInitialStream).toHaveBeenCalledTimes(2))
        expect(mockedInitialStream.mock.calls[1]?.[1]).toBe(mockedInitialStream.mock.calls[0]?.[1])
        expect(mockedStream).not.toHaveBeenCalled()
        expect(await screen.findByText('Recovered answer')).toBeInTheDocument()
        expect(screen.getByTestId('route-path')).toHaveTextContent('/chats/chat-recovered')
        expect(sessionStorage.getItem('uliss.chat-initial-turn.v1')).toBeNull()
    })

    it('renders initial reply chunks before reconciliation loads persisted history', async () => {
        let finishStream: (() => void) | undefined
        mockedInitialStream.mockImplementation(async (_content, _key, options) => {
            options.onChatId('chat-new')
            options.onTurnId('turn-new')
            options.onAppendText('Live answer')
            await new Promise<void>((resolve) => {
                finishStream = resolve
            })
            return 'done'
        })
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-new', turnId: 'turn-new', role: 'USER', status: 'COMPLETE', content: 'First question'},
            {id: 'a-new', turnId: 'turn-new', role: 'ASSISTANT', status: 'COMPLETE', content: 'Saved answer'},
        ]))

        renderNewPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'First question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByText('Live answer')).toBeInTheDocument()
        expect(mockedGetMessages).not.toHaveBeenCalled()
        expect(screen.getByTestId('route-path')).toHaveTextContent('/chats/new')
        expect(sessionStorage.getItem('uliss.chat-initial-turn.v1')).not.toBeNull()
        await act(async () => finishStream?.())
        expect(await screen.findByText('Saved answer')).toBeInTheDocument()
        expect(screen.queryByText('Live answer')).not.toBeInTheDocument()
        expect(screen.getByTestId('route-path')).toHaveTextContent('/chats/chat-new')
        expect(sessionStorage.getItem('uliss.chat-initial-turn.v1')).toBeNull()
    })

    it('sends the web-search choice for one message with the feature flag off', async () => {
        mockedInitialStream.mockImplementation(async (_content, _key, options) => {
            options.onChatId('chat-new')
            options.onTurnId('turn-new')
            return 'done'
        })
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-new', turnId: 'turn-new', role: 'USER', status: 'COMPLETE', content: 'First question'},
            {id: 'a-new', turnId: 'turn-new', role: 'ASSISTANT', status: 'COMPLETE', content: 'Saved answer'},
        ]))

        renderNewPage()
        const input = await screen.findByRole('textbox', {name: 'Message'})
        const webSearch = screen.getByRole('button', {name: 'Web search'})
        expect(webSearch).toHaveAttribute('aria-pressed', 'false')
        await userEvent.click(webSearch)
        expect(webSearch).toHaveAttribute('aria-pressed', 'true')
        await userEvent.type(input, 'First question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByText('Saved answer')).toBeInTheDocument()
        expect(mockedInitialStream.mock.calls[0]?.[2].webSearchRequested).toBe(true)
        expect(screen.getByRole('button', {name: 'Web search'})).toHaveAttribute('aria-pressed', 'false')
    })

    it('shows web search activity even after reply text starts', async () => {
        const steps: Array<() => void> = []
        const step = () => new Promise<void>((resolve) => steps.push(resolve))
        mockedInitialStream.mockImplementation(async (_content, _key, options) => {
            options.onChatId('chat-new')
            options.onTurnId('turn-new')
            await step()
            options.onActivity?.('SEARCHING_NOTES')
            await step()
            options.onActivity?.('THINKING')
            await step()
            options.onAppendText('Live answer')
            options.onActivity?.('SEARCHING_NOTES')
            await step()
            options.onActivity?.('SEARCHING_WEB')
            await step()
            options.onActivity?.('THINKING')
            await step()
            return 'done'
        })
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-new', turnId: 'turn-new', role: 'USER', status: 'COMPLETE', content: 'First question'},
            {id: 'a-new', turnId: 'turn-new', role: 'ASSISTANT', status: 'COMPLETE', content: 'Saved answer'},
        ]))
        const next = async () => act(async () => steps.shift()?.())

        renderNewPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'First question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        const activityLine = () => screen.queryByText(/^(thinking|searching notes|searching the web)…$/)

        expect(await screen.findByText('thinking…')).toBeInTheDocument()
        await next()
        expect(activityLine()).toHaveTextContent('searching notes…')
        await next()
        expect(activityLine()).toHaveTextContent('thinking…')
        await next()
        expect(await screen.findByText('Live answer')).toBeInTheDocument()
        expect(activityLine()).not.toBeInTheDocument()
        await next()
        expect(activityLine()).toHaveTextContent('searching the web…')
        expect(screen.getByText('Live answer')).toBeInTheDocument()
        await next()
        expect(activityLine()).not.toBeInTheDocument()
        await next()
        expect(await screen.findByText('Saved answer')).toBeInTheDocument()
        expect(activityLine()).not.toBeInTheDocument()
    })

    it('starts a turn when the page is served without Web Crypto', async () => {
        const originalCrypto = globalThis.crypto
        Object.defineProperty(globalThis, 'crypto', {configurable: true, value: undefined})
        mockedGetMessages.mockResolvedValueOnce(messagePage([])).mockResolvedValueOnce(messagePage([
            {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', turnId: 'turn-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
        ]))
        mockedStream.mockImplementation(async (_chatId, _content, _idempotencyKey, options) => {
            options.onTurnId('turn-1')
            return 'done'
        })

        try {
            renderPage()
            await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Question')
            await userEvent.click(screen.getByRole('button', {name: 'Send'}))

            await waitFor(() => expect(mockedStream).toHaveBeenCalledOnce())
            expect(mockedStream.mock.calls[0]?.[2])
                .toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
            expect(await screen.findByText('Answer')).toBeInTheDocument()
        } finally {
            Object.defineProperty(globalThis, 'crypto', {configurable: true, value: originalCrypto})
        }
    })

    const covered: ChatMessage[] = [
        {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
        {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
    ]

    it('hides Summarize in a chat without messages', async () => {
        mockedGetMessages.mockResolvedValueOnce(messagePage([]))
        renderPage()

        expect(await screen.findByRole('textbox', {name: 'Message'})).toBeInTheDocument()
        expect(screen.queryByRole('button', {name: 'Summarize'})).not.toBeInTheDocument()
    })

    it('hides Summarize when the latest message is already summarized', async () => {
        mockedGetMessages.mockResolvedValueOnce({
            ...messagePage(covered),
            summary: {throughMessageId: 'a-1', noteId: 'note-1', noteTitle: 'Trip'},
        })
        renderPage()

        expect(await screen.findByText('Answer')).toBeInTheDocument()
        expect(screen.queryByRole('button', {name: 'Summarize'})).not.toBeInTheDocument()
    })

    const tail: ChatMessage[] = [...covered,
        {id: 'u-2', role: 'USER', status: 'COMPLETE', content: 'More'},
        {id: 'a-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Reply'}]

    it('asks what to do with the new messages, naming the main note with its emoji', async () => {
        mockedGetMessages.mockResolvedValueOnce({
            ...messagePage(tail),
            summary: {throughMessageId: 'a-1', noteId: 'note-1', noteTitle: 'Trip', noteIcon: '✈️'},
        })
        renderPage()

        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))

        const dialog = screen.getByRole('dialog', {name: 'Summarize?'})
        expect(within(dialog).getByRole('radio', {name: /^Add to “✈️ Trip”/})).toHaveAttribute('aria-checked', 'true')
        expect(within(dialog).getByRole('radio', {name: /^New note/})).toHaveAttribute('aria-checked', 'false')
        // the name and place of a new note come on the next step only
        expect(within(dialog).queryByRole('button', {name: /^Icon:/})).not.toBeInTheDocument()
    })

    it('adds the new messages to the main note by default', async () => {
        mockedGetMessages.mockResolvedValueOnce({
            ...messagePage(tail),
            summary: {throughMessageId: 'a-1', noteId: 'note-1', noteTitle: 'Trip'},
        })
        mockedSummary.mockResolvedValue({noteId: 'note-1', chatId: 'chat-1', status: 'READY'})
        renderPage()

        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        expect(screen.getByRole('dialog', {name: 'Summarize?'}))
            .toHaveTextContent('New thoughts go to the end of the note. Its text stays as it is.')

        await userEvent.click(screen.getByRole('button', {name: 'Add to note'}))

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledWith('chat-1', expect.any(String), 'note-1'))
        expect(await screen.findByRole('status', {name: 'Summary note'}))
            .toHaveTextContent('Uliss is updating the note — update started')
        expect(screen.queryByRole('button', {name: 'Summarize'})).not.toBeInTheDocument()
    })

    it('explains a conflicting update and refreshes the summary state', async () => {
        // Ends with an assistant reply so the page does not start reconciling a trailing user message.
        mockedGetMessages
            .mockResolvedValueOnce({
                ...messagePage(tail),
                summary: {throughMessageId: 'a-1', noteId: 'note-1', noteTitle: 'Trip'},
            })
            .mockResolvedValueOnce(messagePage(tail))
        mockedSummary.mockRejectedValueOnce(new NoteApiError('http', 'summary request failed (409)', 409))
        renderPage()

        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        await userEvent.click(screen.getByRole('button', {name: 'Add to note'}))

        expect(await screen.findByText('The note changed or is already being updated. Try again in a moment.'))
            .toBeInTheDocument()
        await waitFor(() => expect(mockedGetMessages).toHaveBeenCalledTimes(2))
    })

    it('requires confirmation and exposes the accepted note link', async () => {
        renderPage()
        const summarize = await screen.findByRole('button', {name: 'Summarize'})
        await userEvent.click(summarize)
        expect(screen.getByRole('dialog', {name: 'Create a summary note?'})).toBeInTheDocument()
        expect(mockedSummary).not.toHaveBeenCalled()

        await userEvent.click(summarizeInDialog())
        // No place, no update target: the create request carries neither a note nor a constellation.
        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, undefined, undefined, undefined, null))
        expect(await screen.findByRole('status', {name: 'Summary note'}))
            .toHaveTextContent('Uliss is writing a note — summary started')
        expect(await screen.findByRole('link', {name: 'Open note'})).toHaveAttribute('href', '/notes/note-1')
        // The chat gained a note, so chat lists refresh their note counts.
        expect(notifyChatListChanged).toHaveBeenCalled()
    })

    it('shows the chat title and an actions button in the header', async () => {
        renderPage()

        expect(await screen.findByText('Trip')).toBeInTheDocument()
        expect(screen.getByRole('button', {name: 'Actions for Trip'})).toBeInTheDocument()
    })

    it('leaves the chat route after deleting the open chat from its header', async () => {
        vi.mocked(deleteChat).mockResolvedValue(undefined)
        renderPage()

        await userEvent.click(await screen.findByRole('button', {name: 'Actions for Trip'}))
        await userEvent.click(screen.getByRole('menuitem', {name: 'Delete'}))
        await userEvent.click(screen.getByRole('button', {name: 'Delete'}))

        expect(await screen.findByTestId('chats-route')).toBeInTheDocument()
        expect(deleteChat).toHaveBeenCalledWith('chat-1')
    })

    it.each([
        new NoteApiError('transport', 'connection lost'),
        new NoteApiError('transport', 'request timed out'),
        new NoteApiError('http', 'summary request failed (500)', 500),
        new NoteApiError('protocol', 'invalid summary response'),
    ])('reuses the summary idempotency key after an ambiguous $kind failure', async (failure) => {
        mockedSummary
            .mockRejectedValueOnce(failure)
            .mockResolvedValueOnce({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))

        await userEvent.click(summarizeInDialog())
        // the user's wording, not the technical message
        expect(await screen.findByText(describeError(failure))).toBeInTheDocument()
        const firstKey = mockedSummary.mock.calls[0]?.[1]
        expect(sessionStorage.getItem('uliss.chat-summary.v1:chat-1')).toBe(firstKey)

        await userEvent.click(summarizeInDialog())
        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(2))
        expect(mockedSummary.mock.calls[1]?.[1]).toBe(firstKey)
        expect(sessionStorage.getItem('uliss.chat-summary.v1:chat-1')).toBeNull()
    })

    it('explains a conflicting create and refreshes the summary state', async () => {
        mockedSummary.mockRejectedValueOnce(new NoteApiError('http', 'summary request failed (409)', 409))
        renderPage()

        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        await userEvent.click(summarizeInDialog())

        expect(await screen.findByText('A summary of this chat is already in progress. Try again in a moment.'))
            .toBeInTheDocument()
        await waitFor(() => expect(mockedGetMessages).toHaveBeenCalledTimes(2))
    })

    it('does not replay a stored key for a request with new messages', async () => {
        mockedSummary
            .mockRejectedValueOnce(new NoteApiError('transport', 'connection lost'))
            .mockResolvedValueOnce({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
        const page = renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        await userEvent.click(summarizeInDialog())
        expect(await screen.findByText(describeError(new NoteApiError('transport', '')))).toBeInTheDocument()
        const firstKey = mockedSummary.mock.calls[0]?.[1]

        // The lost request may have been applied; a request covering newer messages needs its own key.
        page.unmount()
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
            {id: 'u-2', role: 'USER', status: 'COMPLETE', content: 'More'},
            {id: 'a-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Reply'},
        ]))
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(2))
        expect(mockedSummary.mock.calls[1]?.[1]).not.toBe(firstKey)
    })

    it('restores the summary idempotency key after a page reload', async () => {
        mockedSummary
            .mockRejectedValueOnce(new NoteApiError('transport', 'connection lost'))
            .mockResolvedValueOnce({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
        const page = renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        await userEvent.click(summarizeInDialog())
        expect(await screen.findByText(describeError(new NoteApiError('transport', '')))).toBeInTheDocument()
        const firstKey = mockedSummary.mock.calls[0]?.[1]

        page.unmount()
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(2))
        expect(mockedSummary.mock.calls[1]?.[1]).toBe(firstKey)
        expect(sessionStorage.getItem('uliss.chat-summary.v1:chat-1')).toBeNull()
    })

    it.each([400, 404, 409])('creates a new key after a definitive %i response', async (status) => {
        mockedSummary
            .mockRejectedValueOnce(new NoteApiError('http', `summary request failed (${status})`, status))
            .mockResolvedValueOnce({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))

        await userEvent.click(summarizeInDialog())
        expect(await screen.findByText(status === 409
            ? 'A summary of this chat is already in progress. Try again in a moment.'
            : describeError(new NoteApiError('http', '', status)))).toBeInTheDocument()
        const rejectedKey = mockedSummary.mock.calls[0]?.[1]
        expect(sessionStorage.getItem('uliss.chat-summary.v1:chat-1')).toBeNull()

        await userEvent.click(summarizeInDialog())
        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(2))
        expect(mockedSummary.mock.calls[1]?.[1]).not.toBe(rejectedKey)
    })

    it('requires reconciliation when a completed stream has no persisted reply', async () => {
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
            ]))
            .mockResolvedValueOnce(messagePage([
                {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
            ]))
        mockedStream.mockResolvedValue('done')
        renderPage()
        const input = await screen.findByRole('textbox', {name: 'Message'})
        await userEvent.type(input, 'Next question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByText(
            'The saved reply could not be confirmed. Retry before sending another message.',
        )).toBeInTheDocument()
        expect(screen.getByRole('button', {name: 'Retry'})).toBeEnabled()
        expect(input).toBeDisabled()
    })

    it('lifts the chat in the chat lists when the stream broke before the turn id arrived', async () => {
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
            ]))
        mockedStream.mockRejectedValue(new Error('connection lost'))
        renderPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Next question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        // The server may have accepted the turn and lifted the chat; the lists refetch once to show the truth.
        await waitFor(() => expect(notifyChatListChanged).toHaveBeenCalledOnce())
    })

    it('drops the reported activity while a broken stream is being reconciled', async () => {
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
            ]))
            .mockImplementation(() => new Promise(() => undefined))
        mockedStream.mockImplementation(async (_chatId, _content, _idempotencyKey, options) => {
            options.onTurnId('turn-2')
            options.onActivity?.('SEARCHING_NOTES')
            return 'error'
        })
        renderPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Next question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByText('thinking…')).toBeInTheDocument()
        expect(screen.queryByText('searching notes…')).not.toBeInTheDocument()
    })

    it('keeps Stop active until the matching PARTIAL reply is persisted', async () => {
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
            ]))
            .mockResolvedValueOnce(messagePage([
                {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
                {id: 'u-2', turnId: 'turn-2', role: 'USER', status: 'COMPLETE', content: 'Next question'},
                {id: 'a-2', turnId: 'turn-2', role: 'ASSISTANT', status: 'PARTIAL', content: 'Partial reply'},
            ]))
        mockedStream.mockImplementation(async (_chatId, _content, _idempotencyKey, options) => {
            options.onTurnId('turn-2')
            options.onAppendText('Partial')
            await new Promise<void>((_resolve, reject) => options.signal?.addEventListener('abort', () => {
                reject(new DOMException('aborted', 'AbortError'))
            }, {once: true}))
            return 'done'
        })
        renderPage()
        const input = await screen.findByRole('textbox', {name: 'Message'})
        await userEvent.type(input, 'Next question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        await userEvent.click(await screen.findByRole('button', {name: 'Stop generation'}))

        expect(await screen.findByText('Partial reply')).toBeInTheDocument()
        await waitFor(() => expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled())
        expect(screen.getByRole('button', {name: 'Summarize'})).toBeEnabled()
        // An accepted turn lifts the chat in the chat lists once; stopping it does not refetch them again.
        expect(notifyChatListChanged).toHaveBeenCalledOnce()
        expect(cancelChatTurn).not.toHaveBeenCalled()
    })

    it('reuses the persisted chat idempotency key when reconciliation is retried', async () => {
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
        ]))
        mockedStream.mockResolvedValue('done')
        renderPage()
        const input = await screen.findByRole('textbox', {name: 'Message'})
        await userEvent.type(input, 'Next question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByRole('button', {name: 'Retry'})).toBeEnabled()
        const firstKey = mockedStream.mock.calls[0]?.[2]
        expect(firstKey).toEqual(expect.any(String))
        expect(JSON.parse(sessionStorage.getItem('uliss.chat-turn.v1:chat-1') ?? '{}'))
            .toMatchObject({idempotencyKey: firstKey, content: 'Next question'})

        await userEvent.click(screen.getByRole('button', {name: 'Retry'}))

        await waitFor(() => expect(mockedStream).toHaveBeenCalledTimes(2))
        expect(mockedStream.mock.calls[1]?.[2]).toBe(firstKey)
    })

    it('persists the header before settling and waits for the exact pending turn', async () => {
        let finishHistory!: (history: ChatMessagePage) => void
        mockedGetMessages.mockResolvedValueOnce(messagePage([])).mockImplementationOnce(() => new Promise((resolve) => {
            finishHistory = resolve
        }))
        mockedStream.mockImplementation(async (_chat, _content, _key, options) => {
            options.onTurnId('turn-2')
            return 'pending'
        })
        renderPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'same')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        expect(await screen.findByText('Saving the reply…')).toBeInTheDocument()
        expect(screen.getByRole('textbox', {name: 'Message'})).toBeDisabled()
        expect(JSON.parse(sessionStorage.getItem('uliss.chat-turn.v1:chat-1') ?? '{}'))
            .toMatchObject({turnId: 'turn-2', content: 'same'})
        await act(async () => finishHistory(messagePage([
            {id: 'u-2', turnId: 'turn-2', role: 'USER', status: 'COMPLETE', content: 'same'},
            {id: 'a-2', turnId: 'turn-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Saved answer'},
        ])))
        expect(await screen.findByText('Saved answer')).toBeInTheDocument()
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
        expect(mockedStream).toHaveBeenCalledOnce()
    })

    it('keeps waiting for a turn generating elsewhere while its lease is live', async () => {
        vi.useFakeTimers({shouldAdvanceTime: true})
        try {
            mockedGetMessages.mockResolvedValue(messagePage([]))
            mockedStream.mockImplementation(async (_chat, _content, _key, options) => {
                options.onTurnId('turn-2')
                options.onPending?.(120_000)
                return 'pending'
            })
            renderPage()
            await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'same')
            await userEvent.click(screen.getByRole('button', {name: 'Send'}))
            expect(await screen.findByText('Saving the reply…')).toBeInTheDocument()

            await act(async () => {
                await vi.advanceTimersByTimeAsync(60_000)
            })
            expect(screen.queryByText(/could not be confirmed/)).not.toBeInTheDocument()

            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u-2', turnId: 'turn-2', role: 'USER', status: 'COMPLETE', content: 'same'},
                {id: 'a-2', turnId: 'turn-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Saved elsewhere'},
            ]))
            await act(async () => {
                await vi.advanceTimersByTimeAsync(3_000)
            })
            expect(await screen.findByText('Saved elsewhere')).toBeInTheDocument()
        } finally {
            vi.useRealTimers()
        }
    })

    it('recovers a saved turn after reload without replaying generation', async () => {
        sessionStorage.setItem('uliss.chat-turn.v1:chat-1', JSON.stringify({
            idempotencyKey: 'key-2', turnId: 'turn-2', content: 'same',
        }))
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-2', turnId: 'turn-2', role: 'USER', status: 'COMPLETE', content: 'same'},
            {id: 'a-2', turnId: 'turn-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Saved answer'},
        ]))
        renderPage()
        expect(await screen.findByText('Saved answer')).toBeInTheDocument()
        expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled()
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
        expect(mockedStream).not.toHaveBeenCalled()
    })

    it('resends a request cut off by a reload with its own key instead of asking for a retry', async () => {
        sessionStorage.setItem('uliss.chat-turn.v1:chat-1', JSON.stringify({
            idempotencyKey: 'lost-key', content: 'Question',
        }))
        mockedGetMessages.mockResolvedValueOnce(messagePage([]))
        mockedStream.mockImplementation(async (_chat, _content, _key, options) => {
            // the server already has this send: the same key answers with its turn
            options.onTurnId('turn-recovered')
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u', turnId: 'turn-recovered', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a', turnId: 'turn-recovered', role: 'ASSISTANT', status: 'COMPLETE', content: 'Recovered'},
            ]))
            return 'done'
        })
        renderPage()

        expect(await screen.findByText('Recovered')).toBeInTheDocument()
        expect(mockedStream).toHaveBeenCalledOnce()
        expect(mockedStream.mock.calls[0]?.[2]).toBe('lost-key')
        expect(screen.queryByRole('button', {name: 'Retry'})).not.toBeInTheDocument()
        expect(screen.getAllByText('Question')).toHaveLength(1)
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
    })

    it('resends the first message of a new chat cut off by a reload', async () => {
        sessionStorage.setItem('uliss.chat-initial-turn.v1', JSON.stringify({
            idempotencyKey: 'first-key', content: 'Hello', initial: true,
        }))
        mockedInitialStream.mockImplementation(async (_content, _key, options) => {
            options.onChatId('chat-new')
            options.onTurnId('turn-new')
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u', turnId: 'turn-new', role: 'USER', status: 'COMPLETE', content: 'Hello'},
                {id: 'a', turnId: 'turn-new', role: 'ASSISTANT', status: 'COMPLETE', content: 'Hi there'},
            ]))
            return 'done'
        })
        renderNewPage()

        expect(await screen.findByText('Hi there')).toBeInTheDocument()
        expect(mockedInitialStream.mock.calls[0]?.[1]).toBe('first-key')
        await waitFor(() => expect(screen.getByTestId('route-path')).toHaveTextContent('/chats/chat-new'))
    })

    it('regenerates the latest failed reply in its turn when the user asks for it', async () => {
        mockedGetMessages.mockResolvedValueOnce(messagePage([
            {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', turnId: 'turn-1', role: 'ASSISTANT', status: 'FAILED', content: ''},
        ]))
        let finish!: () => void
        mockedRetry.mockImplementation(async (_chat, _turn, _message, options) => {
            options.onTurnId('turn-1')
            options.onAppendText('New answer')
            await new Promise<void>((resolve) => {
                finish = resolve
            })
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-2', turnId: 'turn-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'New answer'},
            ]))
            return 'done'
        })
        renderPage()
        expect(await screen.findByText('failed to reply')).toBeInTheDocument()
        expect(mockedRetry).not.toHaveBeenCalled()

        await userEvent.click(screen.getByRole('button', {name: 'Retry'}))

        expect(await screen.findByText('New answer')).toBeInTheDocument()
        expect(screen.queryByText('failed to reply')).not.toBeInTheDocument()
        expect(screen.getByRole('textbox', {name: 'Message'})).toBeDisabled()
        expect(mockedRetry).toHaveBeenCalledWith('chat-1', 'turn-1', 'a-1', expect.anything())
        expect(JSON.parse(sessionStorage.getItem('uliss.chat-turn.v1:chat-1') ?? '{}'))
            .toMatchObject({turnId: 'turn-1', retryOf: 'a-1'})

        await act(async () => finish())

        await waitFor(() => expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled())
        expect(screen.getAllByText('Question')).toHaveLength(1)
        expect(screen.getAllByText('New answer')).toHaveLength(1)
        expect(screen.queryByRole('button', {name: 'Retry'})).not.toBeInTheDocument()
        expect(mockedStream).not.toHaveBeenCalled()
        expect(notifyChatListChanged).not.toHaveBeenCalled()
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
    })

    it('cancels a retried turn stopped before the server dropped the failed reply', async () => {
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', turnId: 'turn-1', role: 'ASSISTANT', status: 'FAILED', content: ''},
        ]))
        mockedRetry.mockImplementation(async (_chat, _turn, _message, options) => {
            await new Promise<void>((_resolve, reject) => options.signal?.addEventListener('abort', () => {
                reject(new DOMException('aborted', 'AbortError'))
            }, {once: true}))
            return 'done'
        })
        vi.mocked(cancelChatTurn).mockImplementation(async () => {
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-2', turnId: 'turn-1', role: 'ASSISTANT', status: 'CANCELED', content: ''},
            ]))
        })
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Retry'}))
        await userEvent.click(await screen.findByRole('button', {name: 'Stop generation'}))

        await waitFor(() => expect(cancelChatTurn).toHaveBeenCalledWith('chat-1', 'turn-1', expect.any(AbortSignal)))
        expect(await screen.findByText('stopped')).toBeInTheDocument()
        expect(screen.queryByText('failed to reply')).not.toBeInTheDocument()
    })

    it('does not send the first message of a chat again after leaving it mid-reply', async () => {
        mockedGetMessages.mockResolvedValue(messagePage([]))
        mockedInitialStream.mockImplementation(async (_content, _key, options) => {
            options.onChatId('chat-new')
            options.onTurnId('turn-new')
            await new Promise<void>((_resolve, reject) => options.signal?.addEventListener('abort', () => {
                reject(new DOMException('aborted', 'AbortError'))
            }, {once: true}))
            return 'done'
        })
        const {unmount} = renderNewPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Hello')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        await waitFor(() => expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-new')).not.toBeNull())
        unmount()

        expect(sessionStorage.getItem('uliss.chat-initial-turn.v1')).toBeNull()
        renderNewPage()
        expect(await screen.findByText('Nothing said yet')).toBeInTheDocument()
        expect(mockedInitialStream).toHaveBeenCalledOnce()
    })

    it('offers Retry only on the latest failed or interrupted reply', async () => {
        mockedGetMessages.mockResolvedValueOnce(messagePage([
            {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'First'},
            {id: 'a-1', turnId: 'turn-1', role: 'ASSISTANT', status: 'FAILED', content: ''},
            {id: 'u-2', turnId: 'turn-2', role: 'USER', status: 'COMPLETE', content: 'Second'},
            {id: 'a-2', turnId: 'turn-2', role: 'ASSISTANT', status: 'PARTIAL', content: 'Half'},
        ]))
        const {unmount} = renderPage()
        expect(await screen.findByText('interrupted')).toBeInTheDocument()
        expect(screen.getByText('failed to reply')).toBeInTheDocument()
        expect(screen.getAllByRole('button', {name: 'Retry'})).toHaveLength(1)
        unmount()

        mockedGetMessages.mockResolvedValueOnce(messagePage([
            {id: 'u-3', turnId: 'turn-3', role: 'USER', status: 'COMPLETE', content: 'Third'},
            {id: 'a-3', turnId: 'turn-3', role: 'ASSISTANT', status: 'CANCELED', content: ''},
        ]))
        renderPage()
        expect(await screen.findByText('stopped')).toBeInTheDocument()
        expect(screen.queryByRole('button', {name: 'Retry'})).not.toBeInTheDocument()
    })

    it('explains a reply that can no longer be retried and shows the saved history', async () => {
        mockedGetMessages.mockResolvedValueOnce(messagePage([
            {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', turnId: 'turn-1', role: 'ASSISTANT', status: 'FAILED', content: ''},
        ])).mockResolvedValue(messagePage([
            {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', turnId: 'turn-1', role: 'ASSISTANT', status: 'FAILED', content: ''},
        ]))
        mockedRetry.mockRejectedValue(new ChatStreamHttpError(409))
        renderPage()

        await userEvent.click(await screen.findByRole('button', {name: 'Retry'}))

        expect(await screen.findByText('The reply could not be retried (409). Please try again.')).toBeInTheDocument()
        expect(screen.getByText('failed to reply')).toBeInTheDocument()
        expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled()
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
    })

    it('resumes a retry cut off by a reload', async () => {
        sessionStorage.setItem('uliss.chat-turn.v1:chat-1', JSON.stringify({
            idempotencyKey: 'unused', turnId: 'turn-1', content: 'Question', retryOf: 'a-1',
        }))
        // the server already dropped the failed reply and is generating the new one
        mockedGetMessages.mockResolvedValueOnce(messagePage([
            {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
        ]))
        mockedRetry.mockImplementation(async (_chat, _turn, _message, options) => {
            options.onTurnId('turn-1')
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u-1', turnId: 'turn-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a-2', turnId: 'turn-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Generated meanwhile'},
            ]))
            return 'done'
        })
        renderPage()

        expect(await screen.findByText('Generated meanwhile')).toBeInTheDocument()
        expect(mockedRetry).toHaveBeenCalledWith('chat-1', 'turn-1', 'a-1', expect.anything())
        expect(screen.getAllByText('Question')).toHaveLength(1)
    })

    it('uses durable cancellation when Stop has no terminal persisted reply', async () => {
        mockedGetMessages.mockResolvedValue(messagePage([]))
        mockedStream.mockImplementation(async (_chat, _content, _key, options) => {
            options.onTurnId('turn-stop')
            await new Promise<void>((_resolve, reject) => options.signal?.addEventListener('abort', () => {
                reject(new DOMException('aborted', 'AbortError'))
            }, {once: true}))
            return 'done'
        })
        vi.mocked(cancelChatTurn).mockImplementation(async () => {
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u', turnId: 'turn-stop', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a', turnId: 'turn-stop', role: 'ASSISTANT', status: 'CANCELED', content: ''},
            ]))
        })
        renderPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        await userEvent.click(await screen.findByRole('button', {name: 'Stop generation'}))
        await waitFor(() => expect(cancelChatTurn).toHaveBeenCalledWith('chat-1', 'turn-stop', expect.any(AbortSignal)))
        await waitFor(() => expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled())
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
    })

    it.each([400, 404, 409])('clears a definitive chat %i failure and permits a fresh action', async (status) => {
        mockedStream.mockRejectedValue(new ChatStreamHttpError(status))
        renderPage()
        const input = await screen.findByRole('textbox', {name: 'Message'})
        await userEvent.type(input, 'Question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        await waitFor(() => expect(input).toBeEnabled())
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
        const oldKey = mockedStream.mock.calls[0]?.[2]
        await userEvent.type(input, 'Question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        await waitFor(() => expect(mockedStream).toHaveBeenCalledTimes(2))
        expect(mockedStream.mock.calls[1]?.[2]).not.toBe(oldKey)
    })

    it('restores a requested Stop after reload and cancels without starting a stream', async () => {
        sessionStorage.setItem('uliss.chat-turn.v1:chat-1', JSON.stringify({
            idempotencyKey: 'stop-key', turnId: 'turn-stop', content: 'Question', stopRequested: true,
        }))
        mockedGetMessages.mockResolvedValue(messagePage([
            {id: 'u', turnId: 'turn-stop', role: 'USER', status: 'COMPLETE', content: 'Question'},
        ]))
        vi.mocked(cancelChatTurn).mockImplementation(async () => {
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'u', turnId: 'turn-stop', role: 'USER', status: 'COMPLETE', content: 'Question'},
                {id: 'a', turnId: 'turn-stop', role: 'ASSISTANT', status: 'CANCELED', content: ''},
            ]))
        })
        renderPage()
        await waitFor(() => expect(cancelChatTurn).toHaveBeenCalledOnce())
        await waitFor(() => expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled())
        expect(mockedStream).not.toHaveBeenCalled()
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
    })

    it('retains Stop before headers arrive and recovers its turn identity on Retry', async () => {
        mockedGetMessages.mockResolvedValue(messagePage([]))
        mockedStream.mockImplementationOnce(async (_chat, _content, _key, options) => {
            await new Promise<void>((_resolve, reject) => options.signal?.addEventListener('abort', () => {
                reject(new DOMException('aborted', 'AbortError'))
            }, {once: true}))
            return 'done'
        }).mockImplementationOnce(async (_chat, _content, _key, options) => {
            options.onTurnId('recovered-stop')
            expect(options.signal?.aborted).toBe(true)
            throw new DOMException('aborted', 'AbortError')
        })
        vi.mocked(cancelChatTurn).mockImplementation(async () => {
            mockedGetMessages.mockResolvedValue(messagePage([
                {id: 'a', turnId: 'recovered-stop', role: 'ASSISTANT', status: 'CANCELED', content: ''},
            ]))
        })
        renderPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        await userEvent.click(await screen.findByRole('button', {name: 'Stop generation'}))
        expect(await screen.findByRole('button', {name: 'Retry'})).toBeEnabled()
        expect(JSON.parse(sessionStorage.getItem('uliss.chat-turn.v1:chat-1') ?? '{}').stopRequested).toBe(true)
        await userEvent.click(screen.getByRole('button', {name: 'Retry'}))
        await waitFor(() => expect(cancelChatTurn)
            .toHaveBeenCalledWith('chat-1', 'recovered-stop', expect.any(AbortSignal)))
        expect(mockedStream.mock.calls[1]?.[2]).toBe(mockedStream.mock.calls[0]?.[2])
        await waitFor(() => expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled())
    })

    it('retries a failed durable cancellation without restarting generation', async () => {
        sessionStorage.setItem('uliss.chat-turn.v1:chat-1', JSON.stringify({
            idempotencyKey: 'stop-key', turnId: 'turn-stop', content: 'Question', stopRequested: true,
        }))
        mockedGetMessages.mockResolvedValue(messagePage([]))
        vi.mocked(cancelChatTurn).mockRejectedValueOnce(new Error('connection lost'))
            .mockImplementationOnce(async () => {
                mockedGetMessages.mockResolvedValue(messagePage([
                    {id: 'a', turnId: 'turn-stop', role: 'ASSISTANT', status: 'CANCELED', content: ''},
                ]))
            })
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Retry'}))
        await waitFor(() => expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled())
        expect(cancelChatTurn).toHaveBeenCalledTimes(2)
        expect(mockedStream).not.toHaveBeenCalled()
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
    })

    it('loads sequential older pages once and stops at the beginning', async () => {
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'm-3', role: 'USER', status: 'COMPLETE', content: 'Third'},
                {id: 'm-4', role: 'ASSISTANT', status: 'COMPLETE', content: 'Fourth'},
            ], 'm-3', true))
            .mockResolvedValueOnce(messagePage([
                {id: 'm-1', role: 'USER', status: 'COMPLETE', content: 'First'},
                {id: 'm-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Second'},
                {id: 'm-3', role: 'USER', status: 'COMPLETE', content: 'Third'},
            ]))
        const view = renderPage()
        await screen.findByText('Fourth')
        const thread = view.container.querySelector('.message-thread') as HTMLDivElement
        thread.scrollTop = 0

        fireEvent.scroll(thread)

        expect(await screen.findByText('First')).toBeInTheDocument()
        expect(screen.getAllByText('Third')).toHaveLength(1)
        expect(screen.getByText('Beginning of conversation')).toBeInTheDocument()
        fireEvent.scroll(thread)
        expect(mockedGetMessages).toHaveBeenCalledTimes(2)
        expect(mockedGetMessages.mock.calls[1]).toEqual([
            'chat-1', {before: 'm-3', signal: expect.any(AbortSignal)},
        ])
    })

    it('deduplicates an active older request and aborts it when the route changes', async () => {
        let olderSignal: AbortSignal | undefined
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'm-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Latest'},
            ], 'm-2', true))
            .mockImplementationOnce((_chatId, options) => {
                olderSignal = options?.signal
                return new Promise(() => undefined)
            })
        const view = renderPage()
        await screen.findByText('Latest')
        const thread = view.container.querySelector('.message-thread') as HTMLDivElement
        thread.scrollTop = 0

        fireEvent.scroll(thread)
        fireEvent.scroll(thread)
        await waitFor(() => expect(mockedGetMessages).toHaveBeenCalledTimes(2))
        await userEvent.click(screen.getByRole('link', {name: 'Leave chat'}))

        expect(olderSignal?.aborted).toBe(true)
    })

    it('keeps older messages when reconciliation refreshes overlapping latest-page truth', async () => {
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'm-3', role: 'USER', status: 'COMPLETE', content: 'Tail question'},
                {id: 'm-4', role: 'ASSISTANT', status: 'COMPLETE', content: 'Old tail answer'},
            ], 'm-3', true))
            .mockResolvedValueOnce(messagePage([
                {id: 'm-1', role: 'USER', status: 'COMPLETE', content: 'Old question'},
                {id: 'm-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Old answer'},
            ]))
            .mockResolvedValueOnce(messagePage([
                {id: 'm-3', role: 'USER', status: 'COMPLETE', content: 'Tail question'},
                {id: 'm-4', role: 'ASSISTANT', status: 'COMPLETE', content: 'Updated tail answer'},
                {id: 'm-5', turnId: 'turn-new', role: 'USER', status: 'COMPLETE', content: 'New question'},
                {id: 'm-6', turnId: 'turn-new', role: 'ASSISTANT', status: 'COMPLETE', content: 'New answer'},
            ], 'm-3', true))
        mockedStream.mockImplementation(async (_chatId, _content, _key, options) => {
            options.onTurnId('turn-new')
            return 'done'
        })
        const view = renderPage()
        await screen.findByText('Old tail answer')
        const thread = view.container.querySelector('.message-thread') as HTMLDivElement
        thread.scrollTop = 0
        fireEvent.scroll(thread)
        await screen.findByText('Old question')

        await userEvent.type(screen.getByRole('textbox', {name: 'Message'}), 'New question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByText('New answer')).toBeInTheDocument()
        expect(screen.getByText('Old question')).toBeInTheDocument()
        expect(screen.getByText('Updated tail answer')).toBeInTheDocument()
        expect(screen.queryByText('Old tail answer')).not.toBeInTheDocument()
        expect(screen.getAllByText('Tail question')).toHaveLength(1)
    })

    it('rebuilds a stale window and resets its cursor when the latest page no longer overlaps', async () => {
        mockedGetMessages
            .mockResolvedValueOnce(messagePage([
                {id: 'm-3', role: 'USER', status: 'COMPLETE', content: 'Previous tail question'},
                {id: 'm-4', role: 'ASSISTANT', status: 'COMPLETE', content: 'Previous tail answer'},
            ], 'm-3', true))
            .mockResolvedValueOnce(messagePage([
                {id: 'm-1', role: 'USER', status: 'COMPLETE', content: 'Loaded old question'},
                {id: 'm-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Loaded old answer'},
            ]))
            .mockResolvedValueOnce(messagePage([
                {id: 'm-101', role: 'USER', status: 'COMPLETE', content: 'New window start'},
                {id: 'm-102', role: 'ASSISTANT', status: 'COMPLETE', content: 'Another client answer'},
                {id: 'm-103', turnId: 'turn-new', role: 'USER', status: 'COMPLETE', content: 'Current question'},
                {id: 'm-104', turnId: 'turn-new', role: 'ASSISTANT', status: 'COMPLETE', content: 'Current answer'},
            ], 'm-101', true))
            .mockResolvedValueOnce(messagePage([
                {id: 'm-99', role: 'USER', status: 'COMPLETE', content: 'Recovered gap question'},
                {id: 'm-100', role: 'ASSISTANT', status: 'COMPLETE', content: 'Recovered gap answer'},
            ], 'm-99', true))
        mockedStream.mockImplementation(async (_chatId, _content, _key, options) => {
            options.onTurnId('turn-new')
            return 'done'
        })
        const view = renderPage()
        await screen.findByText('Previous tail answer')
        const thread = view.container.querySelector('.message-thread') as HTMLDivElement
        thread.scrollTop = 0
        fireEvent.scroll(thread)
        await screen.findByText('Loaded old question')

        await userEvent.type(screen.getByRole('textbox', {name: 'Message'}), 'Current question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByText('Current answer')).toBeInTheDocument()
        expect(screen.queryByText('Previous tail answer')).not.toBeInTheDocument()
        expect(screen.queryByText('Loaded old question')).not.toBeInTheDocument()

        thread.scrollTop = 0
        fireEvent.scroll(thread)
        expect(await screen.findByText('Recovered gap question')).toBeInTheDocument()
        expect(mockedGetMessages.mock.calls[3]).toEqual([
            'chat-1', {before: 'm-101', signal: expect.any(AbortSignal)},
        ])
    })

    it('aborts on unmount without durable cancellation and retains the retry identity', async () => {
        let signal: AbortSignal | undefined
        mockedStream.mockImplementation(async (_chat, _content, _key, options) => {
            signal = options.signal
            options.onTurnId('turn-unmounted')
            await new Promise<void>((_resolve, reject) => signal?.addEventListener('abort', () => {
                reject(new DOMException('aborted', 'AbortError'))
            }, {once: true}))
            return 'done'
        })
        const page = renderPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Question')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))
        page.unmount()
        await act(async () => {
        })
        expect(signal?.aborted).toBe(true)
        expect(cancelChatTurn).not.toHaveBeenCalled()
        expect(JSON.parse(sessionStorage.getItem('uliss.chat-turn.v1:chat-1') ?? '{}'))
            .toMatchObject({turnId: 'turn-unmounted'})
    })

    it('clears pending operation identities on sign-out but keeps preferences', () => {
        localStorage.setItem('uliss.tokens', '{}')
        sessionStorage.setItem('uliss.chat-turn.v1:chat-1', '{"turnId":"turn-1"}')
        sessionStorage.setItem('uliss.chat-summary.v1:chat-1', 'key')
        sessionStorage.setItem('preference', 'keep')
        clearSession()
        expect(localStorage.getItem('uliss.tokens')).toBeNull()
        expect(sessionStorage.getItem('uliss.chat-turn.v1:chat-1')).toBeNull()
        expect(sessionStorage.getItem('uliss.chat-summary.v1:chat-1')).toBeNull()
        expect(sessionStorage.getItem('preference')).toBe('keep')
    })
})

describe('ChatPage summary place picker', () => {
    const tree: Constellation[] = [
        {id: 'music', parentId: null, name: 'Music', hue: 264, lightness: 'BASE', noteCount: 0, ownNoteCount: 0},
        {id: 'jazz', parentId: 'music', name: 'Jazz', hue: 264, lightness: 'LIGHT', noteCount: 0, ownNoteCount: 0},
    ]

    const star = (id: string, title: string, constellationId?: string): SkyStar => ({id, title, parentNoteId: null,
        createdAt: '2026-10-20T10:00:00Z', memberships: constellationId ? [{constellationId, main: true}] : []})
    const skyWith = (notes: SkyStar[] = []) => vi.mocked(getSky).mockResolvedValue({constellations: tree, notes})

    beforeEach(() => {
        mockedGetMessages.mockReset().mockResolvedValue(messagePage([
            {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
            {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
        ]))
        mockedSummary.mockReset().mockResolvedValue({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
        vi.mocked(getChat).mockReset().mockResolvedValue({id: 'chat-1', title: 'Trip', noteCount: 0})
        vi.mocked(getSky).mockReset()
        skyWith()
        vi.mocked(listConstellations).mockReset().mockResolvedValue(tree)
        vi.mocked(createConstellation).mockReset()
        sessionStorage.clear()
        localStorage.clear()
    })

    async function openPicker() {
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        return screen.getByRole('dialog', {name: 'Create a summary note?'})
    }

    /** The dialog's "Choose a place" step. */
    const step = () => within(screen.getByRole('dialog', {name: 'Choose a place'}))

    async function openPlace(dialog: HTMLElement) {
        await userEvent.click(within(dialog).getByRole('button', {name: /^Place:/}))
        return screen.findByRole('textbox', {name: 'Find a place…'})
    }

    it('summarizes into the branch picked in the tree', async () => {
        const dialog = await openPicker()
        expect(within(dialog).getByRole('button', {name: 'Place: Choose a place'})).toBeInTheDocument()

        await openPlace(dialog)
        expect(step().getByRole('button', {name: 'Select a place'})).toBeDisabled()
        await userEvent.click(step().getByRole('button', {name: /^Music/}))
        await userEvent.click(step().getByRole('button', {name: /^Jazz/}))
        await userEvent.click(step().getByRole('button', {name: 'Put in Jazz'}))
        // the pick only collapses the field: the summary starts from the dialog's action
        expect(within(dialog).getByRole('button', {name: 'Place: Music › Jazz'})).toHaveFocus()
        expect(mockedSummary).not.toHaveBeenCalled()
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, 'jazz', undefined, undefined, null))
        expect(await screen.findByRole('status', {name: 'Summary note'}))
            .toHaveTextContent('Uliss is writing a note — summary started')
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })

    it('summarizes without a place once a picked one is cleared', async () => {
        const dialog = await openPicker()
        await openPlace(dialog)
        await userEvent.click(step().getByRole('button', {name: /^Music/}))
        await userEvent.click(step().getByRole('button', {name: 'Put in Music'}))

        await userEvent.click(within(dialog).getByRole('button', {name: 'Clear the place'}))
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, undefined, undefined, undefined, null))
    })

    it('closes without a note by its close button and by Escape', async () => {
        const dialog = await openPicker()
        await userEvent.click(within(dialog).getByRole('button', {name: 'Close'}))
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument()

        await userEvent.click(screen.getByRole('button', {name: 'Summarize'}))
        const again = screen.getByRole('dialog', {name: 'Create a summary note?'})
        // the first Escape only steps back from choosing a place
        await openPlace(again)
        await userEvent.keyboard('{Escape}')
        expect(screen.getByRole('dialog', {name: 'Create a summary note?'})).toBeInTheDocument()
        await userEvent.keyboard('{Escape}')

        expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
        expect(mockedSummary).not.toHaveBeenCalled()
    })

    it('creates a constellation from the search and summarizes into it', async () => {
        vi.mocked(createConstellation).mockResolvedValue(
            {id: 'rock', parentId: null, name: 'Rock', hue: 10, lightness: 'BASE', noteCount: 0, ownNoteCount: 0})
        const dialog = await openPicker()

        await userEvent.type(await openPlace(dialog), 'Rock')
        vi.mocked(listConstellations).mockResolvedValue([...tree,
            {id: 'rock', parentId: null, name: 'Rock', hue: 10, lightness: 'BASE', noteCount: 0, ownNoteCount: 0}])
        await userEvent.click(step().getByRole('button', {name: 'Create “Rock”'}))

        expect(createConstellation).toHaveBeenCalledWith('Rock', null)
        await userEvent.click(await screen.findByRole('button', {name: 'Put in Rock'}))
        await userEvent.click(summarizeInDialog())
        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, 'rock', undefined, undefined, null))
    })

    it('explains a deleted constellation, reloads the tree, empties the place and starts nothing', async () => {
        mockedSummary.mockRejectedValueOnce(new NoteApiError('http', 'summary request failed (404)', 404, undefined,
            'CONSTELLATION_NOT_FOUND'))
        const dialog = await openPicker()
        await openPlace(dialog)
        await userEvent.click(step().getByRole('button', {name: /^Music/}))
        await userEvent.click(step().getByRole('button', {name: 'Put in Music'}))
        vi.mocked(getSky).mockResolvedValue({constellations: [tree[1]!].map((item) => ({...item, id: 'other'})), notes: []})
        await userEvent.click(summarizeInDialog())

        expect(await within(dialog).findByText('That constellation no longer exists. Pick another place or leave it empty.'))
            .toBeInTheDocument()
        await waitFor(() => expect(getSky).toHaveBeenCalledTimes(2))
        expect(within(dialog).getByRole('button', {name: 'Place: Choose a place'})).toBeInTheDocument()
        expect(screen.queryByRole('status', {name: 'Summary note'})).not.toBeInTheDocument()
        // The rejected key is dropped, so the next attempt is a new request.
        expect(sessionStorage.getItem('uliss.chat-summary.v1:chat-1')).toBeNull()
    })

    it('explains a branch deleted while creating inside it', async () => {
        vi.mocked(createConstellation).mockRejectedValue(new ConstellationApiError('http', 'gone', 404))
        const dialog = await openPicker()
        await openPlace(dialog)
        await userEvent.click(step().getByRole('button', {name: /^Music/}))
        await userEvent.click(step().getByRole('button', {name: 'New constellation in Music'}))
        await userEvent.type(step().getByRole('textbox', {name: 'New constellation in Music'}), 'Rock{Enter}')

        // the step shows it: the dialog's own message block is hidden under the step
        expect(await step().findByRole('alert')).toHaveTextContent('That constellation no longer exists. Pick another place.')
        await waitFor(() => expect(getSky).toHaveBeenCalledTimes(2))
        expect(mockedSummary).not.toHaveBeenCalled()
    })

    it('offers Retry when the tree does not load and summarizes without a place meanwhile', async () => {
        vi.mocked(getSky).mockRejectedValueOnce(new ConstellationApiError('transport', 'offline'))
        const dialog = await openPicker()

        await userEvent.click(within(dialog).getByRole('button', {name: /^Place:/}))
        expect(await screen.findByText('Could not load the constellations.')).toBeInTheDocument()
        await userEvent.click(step().getByRole('button', {name: 'Retry'}))
        expect(await screen.findByRole('button', {name: /^Music/})).toBeInTheDocument()
        await userEvent.click(step().getByRole('button', {name: 'Back'}))
        expect(within(dialog).getByRole('button', {name: 'Place: Choose a place'})).toHaveFocus()

        await userEvent.click(summarizeInDialog())
        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, undefined, undefined, undefined, null))
    })

    it('names the new note with what the user typed', async () => {
        const dialog = await openPicker()

        await userEvent.type(within(dialog).getByRole('textbox', {name: 'Name'}), 'Giant Steps')
        await openPlace(dialog)
        await userEvent.click(step().getByRole('button', {name: /^Music/}))
        await userEvent.click(step().getByRole('button', {name: 'Put in Music'}))
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, 'music', undefined, 'Giant Steps', null))
    })

    it('gives the new note the emoji picked over the card, never one of its own', async () => {
        const dialog = await openPicker()

        await userEvent.click(within(dialog).getByRole('button', {name: 'Icon: none'}))
        const picker = screen.getByRole('dialog', {name: 'Choose an icon'})
        await userEvent.click(await within(picker).findByRole('button', {name: 'saxophone'}))
        expect(screen.queryByRole('dialog', {name: 'Choose an icon'})).not.toBeInTheDocument()
        expect(within(dialog).getByRole('button', {name: 'Icon: 🎷'})).toHaveFocus()
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, undefined, undefined, undefined, '🎷'))
    })

    it('changes and removes the emoji before summarizing, and Escape closes only the picker', async () => {
        const dialog = await openPicker()
        const iconButton = (name: string) => within(dialog).getByRole('button', {name})

        await userEvent.click(iconButton('Icon: none'))
        await userEvent.click(await screen.findByRole('button', {name: 'thumbs up, medium skin tone'}))
        await userEvent.click(iconButton('Icon: 👍🏽'))
        fireEvent.keyDown(screen.getByRole('dialog', {name: 'Choose an icon'}), {key: 'Escape'})
        expect(screen.queryByRole('dialog', {name: 'Choose an icon'})).not.toBeInTheDocument()
        expect(screen.getByRole('dialog', {name: 'Create a summary note?'})).toBeInTheDocument()

        await userEvent.click(iconButton('Icon: 👍🏽'))
        await userEvent.click(screen.getByRole('button', {name: 'Remove the icon'}))
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, undefined, undefined, undefined, null))
    })

    it('holds the summary while the name is too long, keeping its action in place', async () => {
        const dialog = await openPicker()
        const name = within(dialog).getByRole('textbox', {name: 'Name'})

        fireEvent.change(name, {target: {value: 'x'.repeat(51)}})
        const summarize = summarizeInDialog()
        expect(summarize).toBeDisabled()
        await userEvent.click(summarize)
        expect(mockedSummary).not.toHaveBeenCalled()

        fireEvent.change(name, {target: {value: 'x'.repeat(50)}})
        expect(summarize).toBeEnabled()
        await userEvent.click(summarize)
        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, undefined, undefined, 'x'.repeat(50), null))
    })

    it('gives a request with another name a new key after an ambiguous failure', async () => {
        mockedSummary
            .mockRejectedValueOnce(new NoteApiError('transport', 'connection lost'))
            .mockResolvedValueOnce({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
        const dialog = await openPicker()
        const name = within(dialog).getByRole('textbox', {name: 'Name'})
        await userEvent.type(name, 'Blue Train')
        await userEvent.click(summarizeInDialog())
        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(1))

        // the lost request may have named the note already; a retry with another name must not replay it
        await userEvent.clear(name)
        await userEvent.type(name, 'Giant Steps')
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(2))
        expect(mockedSummary.mock.calls[1]?.[1]).not.toBe(mockedSummary.mock.calls[0]?.[1])
    })

    it('summarizes under a note found in the tree', async () => {
        skyWith([star('bowie', 'Bowie', 'music')])
        const dialog = await openPicker()

        await userEvent.type(await openPlace(dialog), 'bow')
        expect(step().getByRole('button', {name: /^Bowie/})).toHaveAttribute('aria-pressed', 'true')
        await userEvent.click(step().getByRole('button', {name: 'Put under Bowie'}))
        expect(within(dialog).getByRole('button', {name: 'Place: Music › Bowie'})).toBeInTheDocument()
        await userEvent.click(summarizeInDialog())

        await waitFor(() => expect(mockedSummary)
            .toHaveBeenCalledWith('chat-1', expect.any(String), undefined, undefined, 'bowie', undefined, null))
    })

    it('explains a deleted parent note and reloads the tree', async () => {
        skyWith([star('gone', 'Gone')])
        mockedSummary.mockRejectedValueOnce(new NoteApiError('http', 'summary request failed (404)', 404, undefined,
            'PARENT_NOTE_NOT_FOUND'))
        const dialog = await openPicker()

        await userEvent.type(await openPlace(dialog), 'gone')
        await userEvent.click(step().getByRole('button', {name: 'Put under Gone'}))
        await userEvent.click(summarizeInDialog())

        expect(await within(dialog).findByText('That note no longer exists. Pick another place or leave it empty.'))
            .toBeInTheDocument()
        await waitFor(() => expect(getSky).toHaveBeenCalledTimes(2))
    })

    const summarizedTail: ChatMessage[] = [
        {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
        {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
        {id: 'u-2', role: 'USER', status: 'COMPLETE', content: 'More'},
        {id: 'a-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Reply'},
    ]
    const mainSummary = {throughMessageId: 'a-1', noteId: 'trip', noteTitle: 'Trip'}

    /** A summarized chat with new messages, on the new-note step of its Summarize dialog. */
    async function openNewNoteStep(stars = [star('trip', 'Trip', 'music')]) {
        skyWith(stars)
        mockedGetMessages.mockReset().mockResolvedValue({...messagePage(summarizedTail), summary: mainSummary})
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        const choice = screen.getByRole('dialog', {name: 'Summarize?'})
        await userEvent.click(within(choice).getByRole('radio', {name: /^New note/}))
        expect(choice).toHaveTextContent('The new messages become a separate note with its own name and place.')
        // the default place needs the tree, read while the choice is on screen
        await waitFor(() => expect(getSky).toHaveBeenCalled())
        await act(async () => undefined)
        await userEvent.click(within(choice).getByRole('button', {name: 'Next'}))
        return screen.findByRole('dialog', {name: 'New note'})
    }

    it('saves the new messages as a note under the main one, branched from it', async () => {
        mockedSummary.mockResolvedValue({noteId: 'note-2', chatId: 'chat-1', status: 'GENERATING'})
        const dialog = await openNewNoteStep()

        expect(await within(dialog).findByRole('button', {name: 'Place: Music › Trip'})).toBeInTheDocument()
        await userEvent.type(within(dialog).getByRole('textbox', {name: 'Name'}), 'Blackstar')
        await userEvent.click(within(dialog).getByRole('button', {name: 'Summarize'}))

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledWith(
            'chat-1', expect.any(String), undefined, undefined, 'trip', 'Blackstar', null, 'trip'))
        expect(await screen.findByRole('link', {name: 'Open note'})).toHaveAttribute('href', '/notes/note-2')
        expect(screen.queryByRole('button', {name: 'Summarize'})).not.toBeInTheDocument()
    })

    it('saves a new note without a place once the default place is cleared', async () => {
        const dialog = await openNewNoteStep()

        await userEvent.click(await within(dialog).findByRole('button', {name: /^Clear/}))
        await userEvent.click(within(dialog).getByRole('button', {name: 'Summarize'}))

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledWith(
            'chat-1', expect.any(String), undefined, undefined, undefined, undefined, null, 'trip'))
    })

    it('leaves a new note without a place when the main note is untitled', async () => {
        const dialog = await openNewNoteStep([])

        expect(within(dialog).getByRole('button', {name: 'Place: Choose a place'})).toBeInTheDocument()
        await userEvent.click(within(dialog).getByRole('button', {name: 'Summarize'}))

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledWith(
            'chat-1', expect.any(String), undefined, undefined, undefined, undefined, null, 'trip'))
    })

    it('resets the place of a new note whose parent was deleted', async () => {
        mockedSummary.mockRejectedValueOnce(new NoteApiError('http', 'summary request failed (404)', 404, undefined,
            'PARENT_NOTE_NOT_FOUND'))
        const dialog = await openNewNoteStep()
        await within(dialog).findByRole('button', {name: 'Place: Music › Trip'})

        await userEvent.click(within(dialog).getByRole('button', {name: 'Summarize'}))

        expect(await within(dialog).findByText('That note no longer exists. Pick another place or leave it empty.'))
            .toBeInTheDocument()
        await waitFor(() => expect(within(dialog).getByRole('button', {name: 'Place: Choose a place'}))
            .toBeInTheDocument())
    })

    it('never replays the key of an add to the note for a new note', async () => {
        skyWith([star('trip', 'Trip', 'music')])
        mockedGetMessages.mockReset().mockResolvedValue({...messagePage(summarizedTail), summary: mainSummary})
        mockedSummary.mockRejectedValueOnce(new NoteApiError('transport', 'connection lost'))
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Summarize'}))
        const choice = screen.getByRole('dialog', {name: 'Summarize?'})
        await userEvent.click(within(choice).getByRole('button', {name: 'Add to note'}))
        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(1))

        // the lost update may have been applied; a new note must not come back as its replay
        await userEvent.click(within(choice).getByRole('radio', {name: /^New note/}))
        await userEvent.click(within(choice).getByRole('button', {name: 'Next'}))
        await userEvent.click(within(await screen.findByRole('dialog', {name: 'New note'}))
            .getByRole('button', {name: 'Summarize'}))

        await waitFor(() => expect(mockedSummary).toHaveBeenCalledTimes(2))
        expect(mockedSummary.mock.calls[1]?.[1]).not.toBe(mockedSummary.mock.calls[0]?.[1])
    })

    it('goes back from the new note to the choice, keeping the choice', async () => {
        const dialog = await openNewNoteStep()

        await userEvent.click(within(dialog).getByRole('button', {name: 'Back'}))

        const choice = screen.getByRole('dialog', {name: 'Summarize?'})
        expect(within(choice).getByRole('radio', {name: /^New note/})).toHaveAttribute('aria-checked', 'true')
        expect(mockedSummary).not.toHaveBeenCalled()
    })

    it('closes the new note step when the chat has lost its main note', async () => {
        const dialog = await openNewNoteStep()
        mockedSummary.mockRejectedValueOnce(new NoteApiError('http', 'summary request failed (409)', 409))
        mockedGetMessages.mockResolvedValue(messagePage(summarizedTail))

        await userEvent.click(within(dialog).getByRole('button', {name: 'Summarize'}))

        // the typed name and place must not become a summary of the whole chat
        await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
        expect(mockedSummary).toHaveBeenCalledTimes(1)
    })
})

describe('ChatPage unsummarized tail limit', () => {
    const history: ChatMessage[] = [
        {id: 'u-1', role: 'USER', status: 'COMPLETE', content: 'Question'},
        {id: 'a-1', role: 'ASSISTANT', status: 'COMPLETE', content: 'Answer'},
    ]
    const limits = {softChars: 2000, hardChars: 3000, summaryInputChars: 4000}

    function pageWithTail(chars: number, summarizing = false): ChatMessagePage {
        return {...messagePage(history), tail: {chars, ...limits, summarizing}}
    }

    beforeEach(() => {
        mockedGetMessages.mockReset()
        mockedSummary.mockReset()
        mockedStream.mockReset()
        mockedInitialStream.mockReset()
        mockedRetry.mockReset()
        vi.mocked(getChat).mockReset().mockResolvedValue({id: 'chat-1', title: 'Trip', noteCount: 0})
        sessionStorage.clear()
        localStorage.clear()
        mockedSummary.mockResolvedValue({noteId: 'note-1', chatId: 'chat-1', status: 'GENERATING'})
    })

    it('suggests saving a long chat under Summarize and still lets the user write', async () => {
        mockedGetMessages.mockResolvedValue(pageWithTail(2500))
        renderPage()

        expect(await screen.findByText('This chat is getting long — save it to a note')).toBeInTheDocument()
        expect(screen.getByRole('button', {name: 'Summarize'})).toBeEnabled()
        expect(screen.getByRole('textbox', {name: 'Message'})).toBeInTheDocument()
    })

    it('says nothing about the length of a chat under the soft limit', async () => {
        mockedGetMessages.mockResolvedValue(pageWithTail(2000))
        renderPage()

        expect(await screen.findByRole('textbox', {name: 'Message'})).toBeInTheDocument()
        expect(screen.queryByText(/getting long/)).not.toBeInTheDocument()
    })

    it('replaces the composer with a banner past the hard limit, whose action opens Summarize', async () => {
        mockedGetMessages.mockResolvedValue(pageWithTail(3001))
        renderPage()

        const banner = await screen.findByRole('region', {name: 'This chat is too long. Save it to a note to continue'})
        expect(screen.queryByRole('textbox', {name: 'Message'})).not.toBeInTheDocument()

        await userEvent.click(within(banner).getAllByRole('button', {name: 'Summarize'})[0])
        expect(screen.getByRole('dialog', {name: 'Create a summary note?'})).toBeInTheDocument()
    })

    it('keeps a refused message in the banner and gives it back once the summary shrinks the tail', async () => {
        vi.useFakeTimers({shouldAdvanceTime: true})
        try {
            mockedGetMessages.mockResolvedValue(pageWithTail(2900))
            mockedStream.mockRejectedValue(new ChatStreamHttpError(409, 'CHAT_TAIL_LIMIT'))
            renderPage()
            await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'One more thing')
            await userEvent.click(screen.getByRole('button', {name: 'Send'}))

            const banner = await screen.findByRole('region', {name: /too long/})
            expect(within(banner).getByText('Not sent')).toBeInTheDocument()
            expect(within(banner).getByText('«One more thing»')).toBeInTheDocument()
            // the block is explained by the banner, not by a generic rejection notice
            expect(screen.queryByRole('alert')).not.toBeInTheDocument()

            await userEvent.click(within(banner).getAllByRole('button', {name: 'Summarize'})[0])
            await userEvent.click(summarizeInDialog())
            expect(await within(banner).findByText('saving the chat to a note…')).toBeInTheDocument()
            // the action is hidden, not removed, so the banner keeps its height
            expect(within(banner).queryByRole('button', {name: 'Summarize'})).not.toBeInTheDocument()
            expect(banner.querySelector('.chat-tail-banner-actions button')).toBeDisabled()

            mockedGetMessages.mockResolvedValue({...pageWithTail(0), summary: {
                throughMessageId: 'a-1', noteId: 'note-1', noteTitle: 'Trip',
            }})
            await act(async () => {
                await vi.advanceTimersByTimeAsync(5_000)
            })

            const input = await screen.findByRole('textbox', {name: 'Message'})
            expect(input).toHaveValue('One more thing')
            expect(input).toHaveFocus()
            expect(screen.queryByRole('region', {name: /too long/})).not.toBeInTheDocument()
            expect(mockedGetMessages).toHaveBeenLastCalledWith('chat-1', expect.objectContaining({limit: 1}))
        } finally {
            vi.useRealTimers()
        }
    })

    it('lets a later long tail under the hard limit write again once a summary lifted a refusal', async () => {
        vi.useFakeTimers({shouldAdvanceTime: true})
        try {
            mockedGetMessages.mockResolvedValue(pageWithTail(2900))
            mockedStream.mockRejectedValueOnce(new ChatStreamHttpError(409, 'CHAT_TAIL_LIMIT'))
            renderPage()
            await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Long text')
            await userEvent.click(screen.getByRole('button', {name: 'Send'}))
            const banner = await screen.findByRole('region', {name: /too long/})
            await userEvent.click(within(banner).getAllByRole('button', {name: 'Summarize'})[0])
            await userEvent.click(summarizeInDialog())

            mockedGetMessages.mockResolvedValue(pageWithTail(0))
            await act(async () => {
                await vi.advanceTimersByTimeAsync(5_000)
            })
            await screen.findByRole('textbox', {name: 'Message'})

            // the chat grows back to the refused size, still under the hard limit
            mockedGetMessages.mockResolvedValue({...pageWithTail(2900), messages: [...history,
                {id: 'u-2', turnId: 'turn-2', role: 'USER', status: 'COMPLETE', content: 'Long text'},
                {id: 'a-2', turnId: 'turn-2', role: 'ASSISTANT', status: 'COMPLETE', content: 'Long reply'}]})
            mockedStream.mockImplementationOnce(async (_chat, _content, _key, options) => {
                options.onTurnId('turn-2')
                return 'done'
            })
            const readsBefore = mockedGetMessages.mock.calls.length
            await userEvent.click(screen.getByRole('button', {name: 'Send'}))
            await waitFor(() => expect(mockedStream).toHaveBeenCalledTimes(2))
            await waitFor(() => expect(mockedGetMessages.mock.calls.length).toBeGreaterThan(readsBefore))
            // idle again with the composer, not the banner
            await waitFor(() => expect(screen.getByRole('textbox', {name: 'Message'})).toBeEnabled())
            expect(screen.queryByRole('region', {name: /too long/})).not.toBeInTheDocument()
        } finally {
            vi.useRealTimers()
        }
    })

    it('keeps Summarize disabled while the tail reports a running summary', async () => {
        mockedGetMessages.mockResolvedValue(pageWithTail(1000, true))
        renderPage()

        expect(await screen.findByRole('button', {name: 'Summarize'})).toBeDisabled()
    })

    it('stays blocked after a refusal while the tail has not shrunk', async () => {
        mockedGetMessages.mockResolvedValue(pageWithTail(2900))
        mockedStream.mockRejectedValue(new ChatStreamHttpError(409, 'CHAT_TAIL_LIMIT'))
        renderPage()
        await userEvent.type(await screen.findByRole('textbox', {name: 'Message'}), 'Long text')
        await userEvent.click(screen.getByRole('button', {name: 'Send'}))

        expect(await screen.findByRole('region', {name: /too long/})).toBeInTheDocument()
        expect(mockedStream).toHaveBeenCalledOnce()
    })
})
