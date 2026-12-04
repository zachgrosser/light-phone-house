package com.zachgrosser.house

import java.net.URI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

// No Android classes in here, so it can all be unit tested.

// What House supports, in picker order. Locks and alarms are left out on purpose.
enum class EntityKind(val heading: String, val domains: Set<String>) {
    Light("Lights", setOf("light")),
    Switch("Switches", setOf("switch")),
    Fan("Fans", setOf("fan")),
    Cover("Blinds and garage doors", setOf("cover")),
    Climate("Thermostats", setOf("climate")),
    Toggle("Toggles", setOf("input_boolean")),
    Scene("Scenes", setOf("scene")),
    Script("Scripts", setOf("script")),
    Button("Buttons", setOf("button", "input_button")),
    ;

    companion object {
        fun of(entityId: String): EntityKind? = entries.firstOrNull { domainOf(entityId) in it.domains }
    }
}

fun domainOf(entityId: String): String = entityId.substringBefore('.')

data class Entity(
    val id: String,
    val state: String,
    val name: String,
    val memberCount: Int? = null,
    val climate: Climate? = null,
) {
    val kind: EntityKind? get() = EntityKind.of(id)
}

@Serializable
data class Shortcut(val entityId: String, val name: String)

data class ServiceCall(
    val domain: String,
    val service: String,
    val entityId: String,
    val data: Map<String, JsonPrimitive> = emptyMap(),
)

// isAction: scenes, scripts and buttons, which just run and have no state worth showing.
data class Status(val label: String, val isOn: Boolean? = null, val isAction: Boolean = false) {
    companion object {
        val Unavailable = Status("Unavailable")
    }
}

internal val UNAVAILABLE_STATES = setOf("unavailable", "unknown")

fun statusOf(kind: EntityKind, state: String, climate: Climate? = null): Status {
    if (state in UNAVAILABLE_STATES && kind !in ACTION_KINDS) return Status.Unavailable
    return when (kind) {
        EntityKind.Light, EntityKind.Switch, EntityKind.Fan, EntityKind.Toggle -> when (state) {
            "on" -> Status("On", isOn = true)
            "off" -> Status("Off", isOn = false)
            else -> Status(state.replaceFirstChar { it.uppercaseChar() })
        }
        EntityKind.Cover -> when (state) {
            "open" -> Status("Open")
            "closed" -> Status("Closed")
            "opening" -> Status("Opening")
            "closing" -> Status("Closing")
            else -> Status(state.replaceFirstChar { it.uppercaseChar() })
        }
        EntityKind.Climate -> when {
            state == "off" -> Status("Off")
            climate?.current != null -> Status(formatTemperature(climate.current))
            else -> Status(modeLabel(state))
        }
        EntityKind.Scene, EntityKind.Script -> Status("Run", isAction = true)
        EntityKind.Button -> Status("Press", isAction = true)
    }
}

private val ACTION_KINDS = setOf(EntityKind.Scene, EntityKind.Script, EntityKind.Button)

// Uses explicit on/off instead of "toggle" so a tap does what the screen showed.
// Returns null if the device is unavailable.
fun tapAction(entityId: String, state: String): ServiceCall? {
    val kind = EntityKind.of(entityId) ?: return null
    val domain = domainOf(entityId)
    if (state in UNAVAILABLE_STATES && kind !in ACTION_KINDS) return null
    val service = when (kind) {
        EntityKind.Light, EntityKind.Switch, EntityKind.Fan, EntityKind.Toggle ->
            if (state == "on") "turn_off" else "turn_on"
        EntityKind.Cover -> if (state == "open" || state == "opening") "close_cover" else "open_cover"
        EntityKind.Scene, EntityKind.Script -> "turn_on"
        EntityKind.Button -> "press"
        // Thermostats open their own screen instead.
        EntityKind.Climate -> return null
    }
    return ServiceCall(domain, service, entityId)
}

fun expectedState(call: ServiceCall): String? = when (call.service) {
    "turn_on" -> if (call.domain in setOf("scene", "script")) null else "on"
    "turn_off" -> "off"
    "open_cover" -> "opening"
    "close_cover" -> "closing"
    else -> null
}

private val json = Json { ignoreUnknownKeys = true }

// Handles both /api/states (a list) and /api/states/<id> (one object).
fun parseStates(body: String): List<Entity> {
    val element = json.parseToJsonElement(body)
    val objects = when (element) {
        is JsonArray -> element.filterIsInstance<JsonObject>()
        is JsonObject -> listOf(element)
        else -> emptyList()
    }
    return objects.mapNotNull(::parseEntity)
}

private fun parseEntity(obj: JsonObject): Entity? {
    val id = (obj["entity_id"] as? JsonPrimitive)?.contentOrNull ?: return null
    val state = (obj["state"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
    val attributes = obj["attributes"] as? JsonObject
    val name = (attributes?.get("friendly_name") as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
    // Groups list their members under "entity_id".
    val members = (attributes?.get("entity_id") as? JsonArray)?.size
    val climate = if (domainOf(id) == "climate") parseClimate(state, attributes) else null
    return Entity(id = id, state = state, name = name ?: id, memberCount = members, climate = climate)
}

fun describe(entity: Entity): String? = entity.memberCount?.let { "Group of $it" }

// "homeassistant.local" -> "http://homeassistant.local:8123". No scheme means http on port 8123.
fun normalizeAddress(input: String): String? {
    val trimmed = input.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
    val typedScheme = trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)
    if (!typedScheme && (trimmed.contains("://") || trimmed.contains(':') && trimmed.substringAfter(':').firstOrNull()?.isDigit() != true)) {
        return null
    }
    var text = if (typedScheme) trimmed else "http://$trimmed"
    text = text.trimEnd('/').removeSuffix("/api").trimEnd('/')
    val uri = runCatching { URI(text) }.getOrNull() ?: return null
    val host = uri.host?.ifEmpty { null } ?: return null
    val scheme = uri.scheme.lowercase()
    val port = when {
        uri.port != -1 -> uri.port
        !typedScheme -> 8123
        else -> -1
    }
    val path = uri.rawPath.orEmpty().trimEnd('/')
    return buildString {
        append(scheme).append("://").append(host)
        if (port != -1) append(':').append(port)
        append(path)
    }
}

data class SetupCode(val address: String?, val token: String)

private val TOKEN_PATTERN = Regex("^[A-Za-z0-9._-]{20,}$")

// A QR code can hold just the token, or the address and token separated by whitespace.
fun parseSetupCode(text: String): SetupCode? {
    val parts = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val address = parts.firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }
    val token = parts.filter { it != address && TOKEN_PATTERN.matches(it) }.maxByOrNull { it.length } ?: return null
    return SetupCode(address = address?.let(::normalizeAddress), token = token)
}

// Thermostats. Attribute names are Home Assistant's climate entity attributes.

data class Climate(
    val mode: String,
    val modes: List<String> = emptyList(),
    val current: Double? = null,
    val target: Double? = null,
    val targetLow: Double? = null,
    val targetHigh: Double? = null,
    val action: String? = null,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
) {
    // heat_cool keeps a low and a high instead of one target.
    val isRange: Boolean get() = target == null && targetLow != null && targetHigh != null
}

private fun parseClimate(state: String, attributes: JsonObject?): Climate {
    fun number(key: String) = (attributes?.get(key) as? JsonPrimitive)?.doubleOrNull
    fun text(key: String) = (attributes?.get(key) as? JsonPrimitive)?.contentOrNull
    val modes = (attributes?.get("hvac_modes") as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        .orEmpty()
    return Climate(
        mode = state,
        modes = modes,
        current = number("current_temperature"),
        target = number("temperature"),
        targetLow = number("target_temp_low"),
        targetHigh = number("target_temp_high"),
        action = text("hvac_action"),
        min = number("min_temp"),
        max = number("max_temp"),
        step = number("target_temp_step"),
    )
}

fun temperatureStep(climate: Climate, unit: String?): Double =
    climate.step?.takeIf { it > 0 } ?: if (unit == "°F") 1.0 else 0.5

// Moves by one step, snapped to the step so 21.3 goes to 21.5 rather than 21.8.
fun nudgeTemperature(target: Double, up: Boolean, step: Double, min: Double?, max: Double?): Double {
    val steps = target / step
    val next = if (up) floor(steps + 1e-9) + 1 else ceil(steps - 1e-9) - 1
    var value = next * step
    if (min != null) value = value.coerceAtLeast(min)
    if (max != null) value = value.coerceAtMost(max)
    return (value * 100).roundToLong() / 100.0
}

fun formatTemperature(value: Double): String {
    val tenths = (value * 10).roundToLong()
    val text = if (tenths % 10 == 0L) (tenths / 10).toString() else (tenths / 10.0).toString()
    return "$text°"
}

fun modeLabel(mode: String): String = when (mode) {
    "heat_cool" -> "Heat/Cool"
    "fan_only" -> "Fan only"
    else -> mode.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
}

// hvac_action: heating, cooling, idle, off, drying, fan, preheating, defrosting.
fun actionLabel(action: String?): String? = action
    ?.takeIf { it.isNotBlank() && it != "off" }
    ?.replace('_', ' ')
    ?.replaceFirstChar { it.uppercaseChar() }

fun setTemperatureCall(entityId: String, temperature: Double) =
    ServiceCall("climate", "set_temperature", entityId, mapOf("temperature" to JsonPrimitive(temperature)))

fun setModeCall(entityId: String, mode: String) =
    ServiceCall("climate", "set_hvac_mode", entityId, mapOf("hvac_mode" to JsonPrimitive(mode)))
