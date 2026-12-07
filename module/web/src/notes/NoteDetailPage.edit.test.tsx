import {act, fireEvent, render, screen, waitFor, within} from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import {Route, Routes} from 'react-router-dom'
import {dataRouter} from '../test/dataRouter'
import {beforeEach, describe, expect, it, vi} from 'vitest'
import {
    getNote,
    type Note,
    NoteApiError,
    notifyNotesChanged,
    removeNotePoster,
    renameNote,
    streamNoteStatus,
    updateNote,
} from './noteApi'
import {NoteDetailPage} from './NoteDetailPage'

vi.mock('./noteApi', async (importOriginal) => {
    const actual = await importOriginal<typeof import('./noteApi')>()
    return {
        ...actual,
        getNote: vi.fn(),
        streamNoteStatus: vi.fn(),
        updateNote: vi.fn(),
        renameNote: vi.fn(),
        notifyNotesChanged: vi.fn(),
        removeNotePoster: vi.fn(),
        listSubNotes: vi.fn(() => Promise.resolve([])),
    }
})

vi.mock('emoji-picker-element/database.js', () => import('../test/emojiPickerFake').then((m) => m.databaseModule))
vi.mock('emoji-picker-element/picker.js', () => import('../test/emojiPickerFake').then((m) => m.pickerModule()))

const mockedGetNote = vi.mocked(getNote)
const mockedUpdate = vi.mocked(updateNote)

const saved: Note = {
    id: 'note-1', source: 'CHAT_SUMMARY', status: 'READY', title: 'Idea', content: 'A thought', version: 3,
}

function renderPage() {
    const {router, ui} = dataRouter(<Routes>
        <Route path="/notes/:noteId" element={<NoteDetailPage/>}/>
        <Route path="/notes" element={<p>Notes list</p>}/>
    </Routes>, ['/notes', '/notes/note-1'])
    render(ui)
    return router
}

async function startEditing(note: Note = saved) {
    mockedGetNote.mockResolvedValue(note)
    const router = renderPage()
    await userEvent.click(await screen.findByRole('button', {name: 'Edit note'}))
    return {
        router,
        title: screen.getByRole('textbox', {name: 'Title'}),
        text: await screen.findByRole('textbox', {name: 'Note text'}),
        save: screen.getByRole('button', {name: 'Save'}),
    }
}

describe('NoteDetailPage editing', () => {
    beforeEach(() => {
        mockedGetNote.mockReset()
        mockedUpdate.mockReset()
        vi.mocked(streamNoteStatus).mockReset()
    })

    it('offers editing only for a settled ready note', async () => {
        mockedGetNote.mockResolvedValue({...saved, updating: true})
        vi.mocked(streamNoteStatus).mockReturnValue(new Promise(() => undefined))
        renderPage()

        expect(await screen.findByRole('button', {name: 'Edit note'})).toBeDisabled()
    })

    it('offers no editing for a note that failed', async () => {
        mockedGetNote.mockResolvedValue({id: 'note-1', source: 'CHAT_SUMMARY', status: 'FAILED', content: null})
        renderPage()

        expect(await screen.findByRole('heading', {name: 'Summary failed'})).toBeInTheDocument()
        expect(screen.queryByRole('button', {name: 'Edit note'})).not.toBeInTheDocument()
    })

    it('opens the title and text for editing with nothing to save yet', async () => {
        const {title, text, save} = await startEditing()

        expect(title).toHaveValue('Idea')
        expect(text).toHaveTextContent('A thought')
        expect(save).toBeDisabled()
        expect(screen.queryByRole('button', {name: 'Actions for Idea'})).not.toBeInTheDocument()
    })

    it('saves a new title with the stored text unchanged and shows the saved note', async () => {
        mockedUpdate.mockResolvedValue({...saved, title: 'Better idea', version: 4})
        const {title, save} = await startEditing()

        await userEvent.clear(title)
        await userEvent.type(title, 'Better idea')
        await userEvent.click(save)

        expect(mockedUpdate).toHaveBeenCalledWith('note-1', {title: 'Better idea', content: 'A thought', icon: null, version: 3})
        expect(await screen.findByRole('heading', {name: 'Better idea'})).toBeInTheDocument()
        expect(screen.queryByRole('textbox', {name: 'Note text'})).not.toBeInTheDocument()
        expect(notifyNotesChanged).toHaveBeenCalled()
    })

    it('saves an icon change alone and shows the note named with it', async () => {
        mockedUpdate.mockResolvedValue({...saved, icon: '🎸', version: 4})
        const {save} = await startEditing()
        expect(save).toBeDisabled()

        await userEvent.click(screen.getByRole('button', {name: 'Icon: none'}))
        await userEvent.click(await screen.findByRole('button', {name: 'guitar'}))
        expect(screen.getByRole('button', {name: 'Icon: 🎸'})).toHaveFocus()
        await userEvent.click(save)

        expect(mockedUpdate).toHaveBeenCalledWith('note-1', {title: 'Idea', content: 'A thought', icon: '🎸', version: 3})
        expect(await screen.findByRole('heading', {name: '🎸 Idea'})).toBeInTheDocument()
        expect(screen.getByRole('button', {name: 'Actions for 🎸 Idea'})).toBeInTheDocument()
    })

    it('removes the icon, and a picker closed without a pick changes nothing', async () => {
        mockedUpdate.mockResolvedValue({...saved, version: 4})
        const {save} = await startEditing({...saved, icon: '🎷'})
        expect(screen.getByRole('heading', {name: '🎷 Idea'})).toBeInTheDocument()

        await userEvent.click(screen.getByRole('button', {name: 'Icon: 🎷'}))
        await userEvent.click(screen.getByRole('button', {name: 'Close the picker'}))
        expect(save).toBeDisabled()

        await userEvent.click(screen.getByRole('button', {name: 'Icon: 🎷'}))
        await userEvent.click(screen.getByRole('button', {name: 'Remove the icon'}))
        expect(screen.getByRole('button', {name: 'Icon: none'})).toBeInTheDocument()
        await userEvent.click(save)

        expect(mockedUpdate).toHaveBeenCalledWith('note-1', {title: 'Idea', content: 'A thought', icon: null, version: 3})
    })

    it('saves formatting applied with the toolbar as Markdown', async () => {
        mockedUpdate.mockResolvedValue({...saved, content: '- A thought', version: 4})
        const {save} = await startEditing()

        fireEvent.click(screen.getByRole('button', {name: 'Bulleted list'}))
        await waitFor(() => expect(save).toBeEnabled())
        await userEvent.click(save)

        expect(mockedUpdate).toHaveBeenCalledWith('note-1', {title: 'Idea', content: '- A thought', icon: null, version: 3})
        expect(await screen.findByRole('listitem')).toHaveTextContent('A thought')
    })

    it('edits against the version a rename from the menu produced', async () => {
        mockedGetNote.mockResolvedValue(saved)
        vi.mocked(renameNote).mockResolvedValue({...saved, title: 'Renamed', version: 4})
        mockedUpdate.mockResolvedValue({...saved, title: 'Renamed', content: 'Edited', version: 5})
        renderPage()
        await userEvent.click(await screen.findByRole('button', {name: 'Actions for Idea'}))
        await userEvent.click(screen.getByRole('menuitem', {name: 'Rename'}))
        const field = screen.getByRole('textbox', {name: 'Title'})
        await userEvent.clear(field)
        await userEvent.type(field, 'Renamed')
        await userEvent.click(screen.getByRole('button', {name: 'Save'}))
        await screen.findByRole('heading', {name: 'Renamed'})

        await userEvent.click(screen.getByRole('button', {name: 'Edit note'}))
        await userEvent.type(screen.getByRole('textbox', {name: 'Title'}), '!')
        await userEvent.click(screen.getByRole('button', {name: 'Save'}))

        expect(mockedUpdate).toHaveBeenCalledWith('note-1', {title: 'Renamed!', content: 'A thought', icon: null, version: 4})
    })

    it('keeps the edits and explains when the note changed elsewhere', async () => {
        mockedUpdate.mockRejectedValue(
            new NoteApiError('http', 'note save failed (409)', 409, undefined, 'NOTE_VERSION_CONFLICT'))
        const {title, save} = await startEditing()

        await userEvent.type(title, '!')
        await userEvent.click(save)

        expect(await screen.findByRole('alert')).toHaveTextContent('This note changed elsewhere. Copy your edits and reload.')
        expect(screen.getByRole('textbox', {name: 'Title'})).toHaveValue('Idea!')
    })

    it('explains a refusal while a summary update is running', async () => {
        mockedUpdate.mockRejectedValue(new NoteApiError('http', 'note save failed (409)', 409, undefined, 'NOTE_UPDATING'))
        const {title, save} = await startEditing()

        await userEvent.type(title, '!')
        await userEvent.click(save)

        expect(await screen.findByRole('alert')).toHaveTextContent('Uliss is updating this note. Save again when it finishes.')
    })

    it('cannot save a blank title', async () => {
        const {title, save} = await startEditing()

        await userEvent.clear(title)

        expect(save).toBeDisabled()
    })

    it('leaves editing at once when nothing changed', async () => {
        await startEditing()

        await userEvent.click(screen.getByRole('button', {name: 'Cancel'}))

        expect(screen.queryByRole('textbox', {name: 'Note text'})).not.toBeInTheDocument()
        expect(screen.getByText('A thought')).toBeInTheDocument()
    })

    it('asks before discarding edits, and keeps them when the user stays', async () => {
        const {title} = await startEditing()
        await userEvent.type(title, '!')

        await userEvent.click(screen.getByRole('button', {name: 'Cancel'}))
        expect(screen.getByRole('dialog', {name: 'Discard your edits?'})).toBeInTheDocument()
        await userEvent.click(screen.getByRole('button', {name: 'Keep editing'}))

        expect(screen.getByRole('textbox', {name: 'Title'})).toHaveValue('Idea!')

        await userEvent.click(screen.getByRole('button', {name: 'Cancel'}))
        await userEvent.click(screen.getByRole('button', {name: 'Discard'}))

        expect(screen.queryByRole('textbox', {name: 'Title'})).not.toBeInTheDocument()
        expect(screen.getByRole('heading', {name: 'Idea'})).toBeInTheDocument()
        expect(mockedUpdate).not.toHaveBeenCalled()
    })

    it('holds the browser Back over unsaved edits until the user discards them', async () => {
        const {title, router} = await startEditing()
        await userEvent.type(title, '!')

        await act(() => router.navigate(-1))
        expect(screen.getByRole('dialog', {name: 'Discard your edits?'})).toBeInTheDocument()
        await userEvent.click(screen.getByRole('button', {name: 'Keep editing'}))

        expect(router.state.location.pathname).toBe('/notes/note-1')
        expect(screen.getByRole('textbox', {name: 'Title'})).toHaveValue('Idea!')

        await userEvent.click(screen.getByRole('button', {name: 'Back'}))
        await userEvent.click(screen.getByRole('button', {name: 'Discard'}))

        expect(router.state.location.pathname).toBe('/notes')
        expect(mockedUpdate).not.toHaveBeenCalled()
    })

    it('uses the regular warning when Back returns to a note previously opened from the sidebar', async () => {
        const {router} = await startEditing()
        await act(() => router.navigate('/notes/note-2', {state: {fromSidebarNote: true}}))
        await act(() => router.navigate('/notes/note-1'))
        await userEvent.click(await screen.findByRole('button', {name: 'Edit note'}))
        await userEvent.type(screen.getByRole('textbox', {name: 'Title'}), '!')

        await act(() => router.navigate(-1))

        const dialog = screen.getByRole('dialog', {name: 'Discard your edits?'})
        expect(within(dialog).getByRole('button', {name: 'Discard'})).toBeInTheDocument()
        await userEvent.click(within(dialog).getByRole('button', {name: 'Keep editing'}))
        expect(screen.getByRole('textbox', {name: 'Title'})).toHaveValue('Idea!')
    })

    it('leaves at once without unsaved edits', async () => {
        const {router} = await startEditing()

        await userEvent.click(screen.getByRole('button', {name: 'Back'}))

        expect(router.state.location.pathname).toBe('/notes')
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })

    it('lets the user leave once the edits are saved', async () => {
        mockedUpdate.mockResolvedValue({...saved, title: 'Idea!', version: 4})
        const {title, save, router} = await startEditing()
        await userEvent.type(title, '!')
        await userEvent.click(save)
        await screen.findByRole('heading', {name: 'Idea!'})

        await userEvent.click(screen.getByRole('button', {name: 'Back'}))

        expect(router.state.location.pathname).toBe('/notes')
    })

    it('warns before the tab closes with unsaved edits only', async () => {
        const {title} = await startEditing()
        const unchanged = new Event('beforeunload', {cancelable: true})
        window.dispatchEvent(unchanged)
        expect(unchanged.defaultPrevented).toBe(false)

        await userEvent.type(title, '!')
        const changed = new Event('beforeunload', {cancelable: true})
        window.dispatchEvent(changed)

        expect(changed.defaultPrevented).toBe(true)
    })

    it('renders a note written by hand as Markdown too', async () => {
        mockedGetNote.mockResolvedValue({...saved, source: 'MANUAL', content: '- one\n- two'})
        renderPage()

        expect(await screen.findAllByRole('listitem')).toHaveLength(2)
    })

    it('keeps an open edit and its version when the poster is removed in the panel', async () => {
        const user = userEvent.setup()
        vi.mocked(removeNotePoster).mockResolvedValue()
        mockedUpdate.mockResolvedValue({...saved, title: 'Draft title', version: 4})
        const {title, save} = await startEditing({...saved, poster: {url: 'https://example.com/p.jpg'}})
        await user.clear(title)
        await user.type(title, 'Draft title')

        await user.click(screen.getByRole('button', {name: 'Note details'}))
        await user.click(screen.getByRole('button', {name: 'Remove poster'}))
        await user.click(within(screen.getByRole('dialog', {name: 'Remove the poster?'})).getByRole('button', {name: 'Remove'}))

        expect(await screen.findByRole('button', {name: 'Add poster'})).toBeInTheDocument()
        expect(screen.getByRole('textbox', {name: 'Title'})).toHaveValue('Draft title')
        await user.click(save)
        await waitFor(() => expect(mockedUpdate).toHaveBeenCalledWith('note-1',
            expect.objectContaining({title: 'Draft title', version: 3})))
    })
})
