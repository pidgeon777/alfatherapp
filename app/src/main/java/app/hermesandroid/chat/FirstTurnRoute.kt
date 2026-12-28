package app.hermesandroid.chat

import app.hermesandroid.net.*
import java.util.UUID
import kotlinx.serialization.json.*

internal fun acceptedFirstPrompt(ack: JsonObject?, sid: String, canonical: Boolean): Boolean = if(canonical)
    ack?.str("admission_id")?.isNotBlank()==true && ack["ref"].obj()?.str("session_id")==sid && (ack.str("status") in setOf("started","queued") || ack.str("status")=="terminal" && ack.str("outcome")=="completed")
else ack?.str("status") in setOf("streaming","queued","steered","redirected","accepted","ok")

internal typealias PickRpc = suspend (String, JsonObject) -> JsonElement
internal data class PickFence(val revision: Long, val generation: Long) {
    companion object {
        fun read(r: JsonObject) = r["revision"].version()?.let { v -> r["execution_generation"].version()?.let { PickFence(v,it) } }
        private fun JsonElement?.version() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
    }
}
internal data class PickTarget(val runtime: String, val stored: String, val canonical: Boolean, var fence: PickFence?, val epoch: Int)

/** Never write profile config. A transport ACK alone isn't proof of the effective route. */
internal suspend fun applyFirstPick(pick: DraftPick, target: PickTarget, data: PickerData, checkBinding: () -> Unit,
    call: PickRpc, legacyInfo: suspend () -> JsonObject, confirm: suspend (String) -> Boolean): JsonObject {
    checkBinding()
    val row = requireNotNull(data.row(pick.provider))
    if (pick.explicitModel) requireNotNull(data.option(pick.provider,pick.model))
    val option = requireNotNull(data.capability(pick.provider,pick.model))
    require(pick.effort == null || pick.effort in option.efforts)
    require(pick.fast == null || option.fast == true)
    val sid = target.runtime
    if (target.canonical) check(sid == target.stored && target.fence != null)
    suspend fun rpc(method: String, params: JsonObject): JsonObject {
        checkBinding(); val reply = requireNotNull(call(method,params).obj()); checkBinding(); return reply
    }
    fun route(info: JsonObject) = info.str("model") == pick.model && info.str("provider") in row.names
    val info = if (!pick.explicitModel && pick.effort == null) {
        // Fast-only means inherit the route, but prove this runtime still uses the model that supports it.
        rpc("session.info",buildJsonObject { put("session_id",sid) }).also {
            if (target.canonical) check(it.str("desktop_protocol") == "hermes-gateway-v1" && it.str("profile_name") == pick.owner.profile)
        }
    } else if (target.canonical) {
        check(sid == target.stored); val fence = checkNotNull(target.fence)
        val op = if(pick.explicitModel) "model" else "reasoning"
        suspend fun mutate(token: String?): JsonObject = rpc("session.mutate",buildJsonObject {
            put("session_id",sid); put("request_id",UUID.randomUUID().toString()); put("operation",op)
            put("expected_revision",fence.revision); put("expected_generation",fence.generation)
            put("payload",buildJsonObject {
                if (pick.explicitModel) { put("model",pick.model); put("provider",row.slug); pick.effort?.let { put("reasoning",it) } }
                else put("effort",requireNotNull(pick.effort))
                token?.let { put("confirm",it) }
            })
        })
        var ack = mutate(null)
        if (ack.bool("confirm_required") == true) {
            check(ack.str("target_model") == pick.model && ack.str("target_provider") in row.names)
            val token=requireNotNull(ack.str("confirm")?.takeIf(String::isNotBlank)); check(confirm(requireNotNull(ack.str("confirm_message"))))
            ack=mutate(token)
        }
        check(ack.str("session_id") == sid && ack.str("operation") == op && ack.bool("confirm_required") != true && ack.bool("deferred") != true)
        val next=checkNotNull(PickFence.read(ack)); check(next.revision > fence.revision && next.generation >= fence.generation); target.fence=next
        rpc("session.info",buildJsonObject { put("session_id",sid) }).also { check(it.str("desktop_protocol") == "hermes-gateway-v1" && it.str("profile_name") == pick.owner.profile) }
    } else {
        // One legacy session-only /model command. Never config.set reasoning: older servers wrote it globally.
        val words=listOf(pick.model,row.slug)+listOfNotNull(pick.effort)
        require(words.all { it.isNotBlank() && !it.startsWith('-') && it.none { c -> c.isWhitespace() || c in "\\\"'" } })
        val value = "${pick.model} --provider ${row.slug} --session" + (pick.effort?.let { " --reasoning $it" } ?: "")
        suspend fun set(yes: Boolean) = rpc("config.set",buildJsonObject { put("session_id",sid); put("key","model"); put("value",value); if (yes) put("confirm_expensive_model",true) })
        var ack=set(false)
        if (ack.bool("confirm_required")==true) { check(confirm(requireNotNull(ack.str("confirm_message") ?: ack.str("warning")))); ack=set(true) }
        check(ack.str("key")=="model" && ack.str("value")==pick.model && ack.bool("confirm_required")!=true && ack.bool("deferred")!=true && ack.str("scope") in setOf(null,"session"))
        legacyInfo()
    }
    checkBinding(); check(info.str("profile_name")?.let { it==pick.owner.profile } != false); check(route(info)) { "Gateway did not verify the selected model and provider" }
    pick.effort?.let { e -> check(info.str("reasoning_effort")==e && (info.str("reasoning_effort_wire")==e || e=="none" && option.disable==true && info.str("reasoning_effort_wire")=="")) { "Gateway did not verify the requested thinking level" } }
    return pick.fast?.let { JsonObject(info + ("fast" to JsonPrimitive(setSessionFast(sid,it,::rpc)))) } ?: info
}

/** Same live-session config contract as Hermes Mobile; missing or clamped ACK is not success. */
internal suspend fun setSessionFast(sid: String, requested: Boolean, call: suspend (String,JsonObject) -> JsonObject): Boolean {
    val ack = call("config.set",buildJsonObject { put("session_id",sid); put("key","fast"); put("value",if (requested) "fast" else "normal") })
    val effective = when (ack.str("value")) { "fast", "priority" -> true; "normal", "default" -> false; else -> null }
    check(ack.str("key") == "fast" && ack.str("scope") in setOf(null,"session") && ack.str("session_id")?.let { it == sid } != false &&
        ack.bool("deferred") != true && effective == requested) { app.hermesandroid.tr(app.hermesandroid.R.string.picker_change_unconfirmed) }
    return requested
}
