package io.uliss.featureflags

/** Keys of the flags in the flagd file. [ALL] is what the web client receives. */
object FeatureFlagKeys {
    const val NOTE_RESUMMARIZE = "note-resummarize"
    const val CHAT_WEB_SEARCH = "chat-web-search"

    val ALL: List<String> = listOf(NOTE_RESUMMARIZE, CHAT_WEB_SEARCH)
}
