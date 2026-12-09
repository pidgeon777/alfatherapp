package app.hermesandroid.chat

import androidx.compose.runtime.*
import app.hermesandroid.AppGraph
import app.hermesandroid.net.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class ModelOwner(val device: String, val origin: String, val account: String, val profile: String)
@Serializable internal data class DraftPick(val owner: ModelOwner, val model: String, val provider: String, val effort: String? = null, val explicitModel: Boolean = true, val fast: Boolean? = null)
@Serializable internal data class ModelRoute(val provider: String, val model: String)
@Serializable internal data class PickerPins(val providers: List<String> = emptyList(), val models: List<ModelRoute> = emptyList())
private fun <T> List<T>.toggled(item: T) = if (item in this) this - item else (this + item).takeLast(100)
internal data class PickerModel(val id: String, val label: String?, val reasoning: Boolean?, val disable: Boolean?, val levels: List<String>?, val fast: Boolean? = null, val aliases: List<String> = emptyList()) {
    // Without an exact list these are requested gateway levels, not promises about a provider wire.
    val efforts get() = when {
        reasoning == false -> emptyList()
        levels != null -> levels.distinct().filter { !it.equals("none", true) || disable != false }
        reasoning == true -> REASONING.map { it.first }.filter { it != "none" || disable == true }
        else -> emptyList()
    }
}
internal data class PickerProvider(val slug: String, val title: String, val names: Set<String>, val models: List<PickerModel>, val capabilities: Map<String,PickerModel> = emptyMap())
internal data class PickerData(val providers: List<PickerProvider>, val defaultModel: String?, val defaultProvider: String?, val routes: List<PickerProvider> = providers, val current: Pair<String,PickerModel>? = null) {
    val profileRoute get() = if (defaultModel != null && defaultProvider != null) defaultProvider to defaultModel
        else current?.let { (provider, model) -> provider to model.id }
    fun row(name: String?) = routes.singleOrNull { it.slug == name } ?: routes.singleOrNull { name in it.names }
    fun option(p: String?, m: String?) = row(p)?.models?.singleOrNull { it.id == m }
    fun capability(p: String?, m: String?): PickerModel? {
        val catalog = option(p,m) ?: row(p)?.capabilities?.get(m)
        val overlay = current?.takeIf { (provider, caps) -> caps.id == m && (provider == p || row(p)?.let { provider in it.names } == true) }?.second
        return if (catalog == null) overlay else catalog.copy(
            reasoning = overlay?.reasoning ?: catalog.reasoning,
            disable = catalog.disable ?: overlay?.disable,
            levels = overlay?.levels ?: catalog.levels,
            // Fast eligibility is the authenticated inventory's account-specific assertion.
        )
    }
}
private fun JsonElement?.word() = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
private fun JsonElement?.words() = (this as? JsonArray)?.mapNotNull { it.word() }
internal fun parseCapability(id: String, raw: JsonObject, label: String? = null, aliases: List<String> = emptyList()) = PickerModel(
    id, label, raw.bool("supports_reasoning") ?: raw.bool("reasoning"), raw.bool("can_disable_reasoning"),
    raw["supported_efforts"].words() ?: raw["reasoning_efforts"].words(), raw.bool("fast"), aliases,
)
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
            parseCapability(id, c ?: JsonObject(emptyMap()), o?.get("label").word(), o?.get("aliases").words().orEmpty())
        }.distinctBy { it.id }
        val capabilities = caps.orEmpty().mapNotNull { (id, value) ->
            value.obj()?.takeUnless { id in unavailable }?.let { id to parseCapability(id,it) }
        }.toMap()
        PickerProvider(slug,p["name"].word() ?: slug,p["aliases"].words().orEmpty().toSet()+slug,models,capabilities)
    }
    return PickerData(rows.filter { it.models.isNotEmpty() },r["model"].word(),r["provider"].word(),rows)
}

/** One active owner, one payload, one flight. Nothing from the inventory is serialized to disk. */
internal class ModelCatalog(private val graph: AppGraph) {
    private var key by mutableStateOf<Pair<ModelOwner, Int>?>(null)
    private var value by mutableStateOf<PickerData?>(null)
    private var failure by mutableStateOf(false)
    private var refusal by mutableStateOf(false)
    private var flight: Job? = null
    private var infoFlight: Job? = null
    private var current by mutableStateOf<Pair<String,PickerModel>?>(null)
    fun owner(profile: String): ModelOwner? {
        val a = graph.client.authenticatedOrigin ?: return null
        if (!graph.client.connected.value || graph.client.connectedDashboard.value != a.device || graph.activeDashboard != a.device || !graph.client.matchesOrigin(a)) return null
        return ModelOwner(a.device,a.origin,a.principal,profile)
    }
    fun data(profile: String) = value?.takeIf { key?.first == owner(profile) && key?.second == graph.connectedEpoch }?.copy(current=current)
    fun failed(profile: String) = failure && key?.first == owner(profile)
    fun refused(profile: String) = refusal && key?.first == owner(profile)
    private fun pinKey(who: ModelOwner): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(Json.encodeToString(ModelOwner.serializer(),who).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    fun pins(who: ModelOwner): PickerPins = if (owner(who.profile) != who) PickerPins() else
        graph.store.pickerPins(pinKey(who))?.let { runCatching { Json.decodeFromString(PickerPins.serializer(),it) }.getOrNull() } ?: PickerPins()
    fun pin(who: ModelOwner, slug: String, model: String? = null): PickerPins {
        if (owner(who.profile) != who) return PickerPins()
        val data = data(who.profile) ?: return pins(who)
        if (data.providers.none { it.slug == slug && (model == null || it.models.any { row -> row.id == model }) }) return pins(who)
        val before = pins(who)
        val after = if (model == null) before.copy(providers = before.providers.toggled(slug))
            else before.copy(models = before.models.toggled(ModelRoute(slug,model)))
        graph.store.savePickerPins(pinKey(who),Json.encodeToString(PickerPins.serializer(),after))
        return after
    }
    fun load(profile: String, refresh: Boolean = false) {
        val who = owner(profile) ?: return
        val binding = who to graph.connectedEpoch
        if (key == binding && (!refresh || flight?.isActive == true)) return
        flight?.cancel(); infoFlight?.cancel(); current=null
        if (key != binding) value = null
        key = binding; failure = false; refusal = false
        infoFlight = graph.scope.launch {
            try {
                val info = graph.client.rest("GET",graph.client.withProfile("/api/model/info",profile),reauth=false,dashboard=who.device,cancellable=true).obj() ?: return@launch
                val provider = info["provider"].word() ?: return@launch
                val model = info["model"].word() ?: return@launch
                val capabilities = info["capabilities"].obj() ?: return@launch
                ensureActive()
                if (key == binding && owner(profile) == who) current = provider to parseCapability(model,capabilities).copy(fast=null)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Optional, never replaces inventory. */ }
        }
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
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (key == binding && owner(profile) == who) {
                    failure=true; refusal=e is HttpError && e.code in setOf(401,403)
                    if (refusal) { value=null; current=null; infoFlight?.cancel() }
                }
            }
        }
    }
}
