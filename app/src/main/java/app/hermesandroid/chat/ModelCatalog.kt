package app.hermesandroid.chat

import androidx.compose.runtime.*
import app.hermesandroid.AppGraph
import app.hermesandroid.net.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class ModelOwner(val device: String, val origin: String, val account: String, val profile: String)
@Serializable internal data class DraftPick(val owner: ModelOwner, val model: String, val provider: String, val effort: String? = null, val explicitModel: Boolean = true)
internal data class PickerModel(val id: String, val label: String?, val reasoning: Boolean?, val disable: Boolean?, val levels: List<String>?) {
    // Without an exact list these are requested gateway levels, not promises about a provider wire.
    val efforts get() = if (reasoning == false) emptyList() else (levels ?: REASONING.map { it.first }).filter { it != "none" || disable == true || (levels != null && disable != false) }
}
internal data class PickerProvider(val slug: String, val title: String, val names: Set<String>, val models: List<PickerModel>)
internal data class PickerData(val providers: List<PickerProvider>, val defaultModel: String?, val defaultProvider: String?) {
    fun row(name: String?) = providers.singleOrNull { name in it.names }
    fun option(p: String?, m: String?) = row(p)?.models?.singleOrNull { it.id == m }
}
private fun JsonElement?.word() = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
private fun JsonElement?.words() = (this as? JsonArray)?.mapNotNull { it.word() }
internal fun parsePicker(r: JsonObject): PickerData {
    val rows = requireNotNull(r["providers"] as? JsonArray).mapNotNull { entry ->
        val p = entry.obj() ?: return@mapNotNull null
        if (p.bool("authenticated") == false) return@mapNotNull null
        val slug = p["slug"].word() ?: p["id"].word() ?: p["name"].word() ?: return@mapNotNull null
        val caps = p["capabilities"].obj()
        val unavailable = p["unavailable_models"].words().orEmpty().toSet()
        val models = (p["models"] as? JsonArray).orEmpty().mapNotNull model@{ m ->
            val o = m.obj(); val id = m.word() ?: o?.get("id").word() ?: o?.get("model").word() ?: o?.get("name").word() ?: return@model null
            if (id in unavailable) return@model null
            val c = caps?.get(id).obj() ?: o?.get("capabilities").obj() ?: o
            PickerModel(id,o?.get("label").word(),c?.bool("reasoning"),c?.bool("can_disable_reasoning"),c?.get("supported_efforts").words() ?: c?.get("reasoning_efforts").words())
        }.distinctBy { it.id }
        if (models.isEmpty()) null else PickerProvider(slug,p["name"].word() ?: slug,p["aliases"].words().orEmpty().toSet()+slug,models)
    }
    return PickerData(rows,r["model"].word(),r["provider"].word())
}

/** One active owner, one payload, one flight. Nothing from the inventory is serialized to disk. */
internal class ModelCatalog(private val graph: AppGraph) {
    private var key by mutableStateOf<Pair<ModelOwner, Int>?>(null)
    private var value by mutableStateOf<PickerData?>(null)
    private var failure by mutableStateOf(false)
    private var flight: Job? = null
    fun owner(profile: String): ModelOwner? {
        val a = graph.client.authenticatedOrigin ?: return null
        if (!graph.client.connected.value || graph.client.connectedDashboard.value != a.device || graph.activeDashboard != a.device || !graph.client.matchesOrigin(a)) return null
        return ModelOwner(a.device,a.origin,a.principal,profile)
    }
    fun data(profile: String) = value.takeIf { key?.first == owner(profile) && key?.second == graph.connectedEpoch }
    fun failed(profile: String) = failure && key?.first == owner(profile)
    fun load(profile: String, refresh: Boolean = false) {
        val who = owner(profile) ?: return
        val binding = who to graph.connectedEpoch
        if (key == binding && (!refresh || flight?.isActive == true)) return
        flight?.cancel(); if (key?.first != who) value = null
        key = binding; failure = false
        flight = graph.scope.launch {
            try {
                val params = buildJsonObject { put("explicit_only",true); put("profile",profile); if(refresh) put("refresh",true) }
                // Independent HTTP lane: an inventory probe may take seconds on the serial WS control lane.
                // Only a missing route authorizes trying its RPC twin, never an identity/permission refusal.
                val path = "/api/model/options?explicit_only=true" + if (refresh) "&refresh=true" else ""
                val raw = try { graph.client.rest("GET",graph.client.withProfile(path,profile),reauth=false,dashboard=who.device,cancellable=true) }
                catch(e: HttpError) { if(e.code !in setOf(404,405) || owner(profile)!=who) throw e; graph.client.call("model.options",params) }
                val parsed = withContext(Dispatchers.Default) { parsePicker(requireNotNull(raw.obj())) }
                ensureActive(); if (key == binding && owner(profile) == who) { value=parsed; failure=parsed.providers.isEmpty() }
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                if (key == binding && owner(profile) == who) failure=true
            }
        }
    }
}
