//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.idms

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives an OAuth redirect on the loopback interface (RFC 8252 §7.3), for a native app
 * whose redirect URI is `http://127.0.0.1:<port>/<path>`. The browser is sent to the
 * authorization endpoint; the IdMS redirects it back here, and [receive] gives the full
 * redirect URI to [IdmsClient.complete].
 */
class LoopbackRedirect(redirectUri: String) : AutoCloseable {
    private val uri = URI(redirectUri)
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName(uri.host), if (uri.port > 0) uri.port else 0))
    }
    private val connections: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    /** The redirect URI with the port actually bound (the IdMS must accept it). */
    val boundUri: String = "http://${uri.host}:${server.localPort}${uri.rawPath}"

    /**
     * Waits for the redirect of the authorization request with [state], runs [finish] with its URI (the token request),
     * and only then answers the browser, with what came of it. Browsers open connections ahead of need and leave them
     * idle, and ask for other paths: each connection is read on its own, and only a GET of the redirect URI with this
     * [state] (RFC 6749 §4.1.2, §4.1.2.1, §10.12) counts.
     */
    suspend fun <T> receive(state: String, timeoutMs: Long = 300_000, finish: suspend (String) -> T): T = withContext(Dispatchers.IO) {
        val redirect = CompletableDeferred<Pair<Socket, String>>()
        val acceptor = launch {
            while (true) {
                val socket = try { server.accept() } catch (e: IOException) { break }
                connections += socket
                launch {
                    var handedOver = false
                    try {
                        val target = request(socket)
                        if (target != null && target.substringBefore('?') == uri.rawPath && stateOf(target) == state)
                            handedOver = redirect.complete(socket to "http://${uri.host}:${server.localPort}$target")
                        else if (target != null && target.substringBefore('?') == uri.rawPath)
                            answer(socket, "400 Bad Request", "This is not the sign-in in progress. Return to the app and sign in again.")
                        else if (target != null) answer(socket, "404 Not Found", "Not found")
                    } catch (e: IOException) {
                        // Idle or reset: another connection brings the redirect.
                    } finally {
                        if (!handedOver) { connections -= socket; runCatching { socket.close() } }
                    }
                }
            }
        }
        try {
            val (socket, target) = withTimeoutOrNull(timeoutMs) { redirect.await() } ?: throw IdmsError("no answer from the sign-in page")
            val result = runCatching { finish(target) }
            runCatching {
                result.fold({ answer(socket, "200 OK", "Signed in. You can return to the app.") },
                    { answer(socket, "200 OK", "Sign-in failed: ${it.message ?: it}. Return to the app to try again.") })
            }
            result.getOrThrow()
        } finally {
            close() // ends the accept and the reads, which no cancellation interrupts
            acceptor.cancel()
        }
    }

    /** The target of the GET request on [socket]; null for another method or a connection closed without a request. */
    private fun request(socket: Socket): String? {
        socket.soTimeout = REQUEST_TIMEOUT_MS
        val reader = socket.getInputStream().bufferedReader()
        val line = reader.readLine()?.split(' ') ?: return null
        while (!reader.readLine().isNullOrEmpty()) Unit // headers
        return line.getOrNull(1)?.takeIf { line[0] == "GET" }
    }

    private fun stateOf(target: String): String? = target.substringAfter('?', "").split('&')
        .firstOrNull { it.substringBefore('=') == "state" }
        ?.let { runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrNull() }

    private fun answer(socket: Socket, status: String, body: String) = socket.getOutputStream().write(
        ("HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body").toByteArray())

    override fun close() {
        server.close()
        connections.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 30_000
    }
}
