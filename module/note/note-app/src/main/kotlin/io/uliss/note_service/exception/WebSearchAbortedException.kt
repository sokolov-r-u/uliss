package io.uliss.note_service.exception

/** A checked exception stops Spring AI's tool loop instead of sending its failure back to the model. */
class WebSearchAbortedException(message: String) : Exception(message)
