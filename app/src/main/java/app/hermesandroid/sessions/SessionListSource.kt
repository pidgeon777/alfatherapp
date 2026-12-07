package app.hermesandroid.sessions

import app.hermesandroid.net.HermesClient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Same authenticated REST client, socket and profile binding as the rest of the app. */
internal interface SessionListSource {
    suspend fun catalog(path: String): JsonElement
    suspend fun rpc(method: String): JsonElement
}

internal class GatewaySessionListSource(private val client: HermesClient) : SessionListSource {
    override suspend fun catalog(path: String) = client.rest("GET", client.withProfile(path), cancellable = true)
    override suspend fun rpc(method: String) = client.call(method, JsonObject(emptyMap()))
}
