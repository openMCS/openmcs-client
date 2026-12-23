//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.idms

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Where the client keeps the sign-in of a user who signs in in the browser, so that a restart of the app or of the
 * phone does not ask for it again. TS 33.180 clause 5.11.1: tokens are stored in a protected state; the app's store
 * encrypts it with a key of the Android Keystore.
 */
interface SessionStore {
    /** The text last saved, or null. */
    fun load(): String?
    fun save(text: String)
    fun clear()
}

/**
 * The part of the [Tokens] that is stored: the refresh token (TS 33.180 B.5), and the identities and the nonce of the
 * login, which the answer to a refresh need not repeat. Not the access token: a new one is asked for at the start.
 */
object StoredSession {
    fun encode(tokens: Tokens, issuer: String, client: String): String? {
        val refresh = tokens.refreshToken ?: return null
        fun text(value: String?) = value?.let { JsonPrimitive(it) } ?: JsonNull
        return buildJsonObject {
            put("issuer", text(issuer)); put("client", text(client)); put("refresh_token", text(refresh)); put("nonce", text(tokens.nonce))
            put("mcptt_id", text(tokens.mcpttId)); put("mcdata_id", text(tokens.mcdataId)); put("mcvideo_id", text(tokens.mcvideoId))
            put("sip_uri", text(tokens.sipUri)); put("client_id", text(tokens.clientId))
        }.toString()
    }

    /** The stored tokens, without an access token (expired); null when [text] is not of [issuer] and [client]. */
    fun decode(text: String, issuer: String, client: String): Tokens? {
        val root = Json.parseToJsonElement(text).jsonObject
        fun value(name: String) = root[name]?.jsonPrimitive?.contentOrNull
        if (value("issuer") != issuer || value("client") != client) return null
        return Tokens(accessToken = "", idToken = "", expiresAt = 0, mcpttId = value("mcptt_id"), mcdataId = value("mcdata_id"),
            mcvideoId = value("mcvideo_id"), sipUri = value("sip_uri"), clientId = value("client_id"),
            refreshToken = value("refresh_token") ?: return null, nonce = value("nonce") ?: "")
    }
}
