import {Bubble as DesignBubble, Button, PendingStatus, useMessages} from '@uliss/design-system'
import {memo} from 'react'
import {MarkdownContent} from '../ui/MarkdownContent'
import type {ChatMessageRole, ChatMessageStatus} from './chatApi'
import type {ChatActivity} from './streamChatReply'
import {commonMessages} from '../i18n/common.messages'
import {threadMessages} from './thread.messages'

/**
 * A message as rendered in the thread — a `ChatMessage` plus client-only streaming state: the `pending` flag and the
 * assistant's last reported `activity`.
 */
export type DisplayMessage = {
    id: string
    role: ChatMessageRole
    status: ChatMessageStatus
    content: string
    pending?: boolean
    activity?: ChatActivity
}

type ThreadWords = typeof threadMessages.en

function activityLabel(activity: ChatActivity | undefined, t: ThreadWords): string {
    if (activity === 'SEARCHING_NOTES') return t.searchingNotes
    if (activity === 'SEARCHING_WEB') return t.searchingWeb
    return t.thinking
}

function statusLabel(status: ChatMessageStatus, t: ThreadWords): string | null {
    if (status === 'PARTIAL') return t.interrupted
    if (status === 'FAILED') return t.failedToReply
    if (status === 'CANCELED') return t.stopped
    return null
}

/**
 * A conversation turn as a 2px rule + alignment (DS `Bubble`) — never a capsule, never labelled on
 * the user's side. Extends the DS component with the streaming caret, the pending activity line
 * shown until the reply's first text, and an incomplete status line, all of which reflect real
 * backend state (see `ChatPage` / `chatApi`). Memoized: while a reply streams only its own bubble re-renders, not
 * the markdown of every earlier message.
 */
export const Bubble = memo(function Bubble({role, status, content, pending, activity, onRetry}: DisplayMessage & {
    /** Regenerates this reply; given only to the latest failed or interrupted one. */
    onRetry?: () => void
}) {
    const t = useMessages(threadMessages)
    const common = useMessages(commonMessages)
    const label = pending ? null : statusLabel(status, t)
    const waiting = pending && role === 'ASSISTANT' && content === ''
    const searchingAfterText = pending && role === 'ASSISTANT' && content !== '' && activity === 'SEARCHING_WEB'

    return (
        <div className={role === 'USER' ? 'bubble-adapter bubble-adapter-user' : 'bubble-adapter'}>
            <DesignBubble role={role === 'USER' ? 'me' : 'uliss'}>
                {waiting
                    ? <PendingStatus label={activityLabel(activity, t)} pad="0" minHeight={0}/>
                    : role === 'ASSISTANT'
                    ? <MarkdownContent content={content} pending={pending}/>
                    : <>{content}{pending && <span className="bubble-cursor" aria-hidden/>}</>}
            </DesignBubble>
            {searchingAfterText && <div className="bubble-status-line" role="status">
                <span className="bubble-status">{t.searchingWeb}</span>
            </div>}
            {label && <div className={role === 'USER' ? 'bubble-status-line bubble-status-user' : 'bubble-status-line'}>
                <span className="bubble-status">{label}</span>
                {onRetry && <Button size="sm" variant="quiet" onClick={onRetry}>{common.retry}</Button>}
            </div>}
        </div>
    )
})
