package co.xendit.components.data.network.sessionupdate

/**
 * Opens the session update stream (`GET /api/sessions/{session_id}/stream`, Server-Sent Events).
 *
 * Kept as a small seam over okhttp-sse so [StreamWorker] can be tested without a network.
 * Listener callbacks may be invoked from any thread.
 */
internal interface SessionStreamSource {
  fun open(sessionAuthKey: String, tokenRequestId: String?, listener: Listener): Connection

  interface Connection {
    fun cancel()
  }

  interface Listener {
    /** The server answered with an event stream. */
    fun onOpen()

    /** An event arrived. [type] is the SSE `event:` field, [data] its `data:` payload. */
    fun onEvent(type: String?, data: String)

    /** The server ended the stream cleanly. */
    fun onClosed()

    /**
     * The connection failed.
     * [refused] is true when the server answered but not with a usable stream
     * (an error status or a wrong content type), false for network failures.
     */
    fun onFailure(refused: Boolean)
  }
}
