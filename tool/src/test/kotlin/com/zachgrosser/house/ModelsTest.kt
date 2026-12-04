package com.zachgrosser.house

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

class ModelsTest {

    @Test
    fun `addresses without a scheme get http and port 8123`() {
        assertEquals("http://homeassistant.local:8123", normalizeAddress("homeassistant.local"))
        assertEquals("http://192.168.1.20:8123", normalizeAddress(" 192.168.1.20/ "))
        assertEquals("http://192.168.1.20:8124", normalizeAddress("192.168.1.20:8124"))
    }

    @Test
    fun `addresses with a scheme keep their port, or none`() {
        assertEquals("https://abc123.ui.nabu.casa", normalizeAddress("https://abc123.ui.nabu.casa/"))
        assertEquals("http://homeassistant.local:8123", normalizeAddress("HTTP://homeassistant.local:8123/api"))
        assertEquals("https://example.com/ha", normalizeAddress("https://example.com/ha/"))
    }

    @Test
    fun `things that aren't addresses are refused`() {
        assertNull(normalizeAddress(""))
        assertNull(normalizeAddress("home assistant"))
        assertNull(normalizeAddress("ftp://example.com"))
        assertNull(normalizeAddress("http://"))
        assertNull(normalizeAddress("http:"))
        assertNull(normalizeAddress("homeassistant:"))
    }

    @Test
    fun `entity kinds come from the domain`() {
        assertEquals(EntityKind.Light, EntityKind.of("light.kitchen"))
        assertEquals(EntityKind.Button, EntityKind.of("input_button.doorbell"))
        assertEquals(EntityKind.Toggle, EntityKind.of("input_boolean.guest_mode"))
        assertNull(EntityKind.of("lock.front_door"))
        assertNull(EntityKind.of("sensor.temperature"))
    }

    @Test
    fun `tapping a switch turns it the other way`() {
        assertEquals(ServiceCall("light", "turn_off", "light.kitchen"), tapAction("light.kitchen", "on"))
        assertEquals(ServiceCall("light", "turn_on", "light.kitchen"), tapAction("light.kitchen", "off"))
        assertEquals(ServiceCall("fan", "turn_on", "fan.office"), tapAction("fan.office", "off"))
    }

    @Test
    fun `tapping a cover opens or closes it`() {
        assertEquals("close_cover", tapAction("cover.garage", "open")?.service)
        assertEquals("close_cover", tapAction("cover.garage", "opening")?.service)
        assertEquals("open_cover", tapAction("cover.garage", "closed")?.service)
    }

    @Test
    fun `scenes, scripts and buttons run whatever their state`() {
        // A scene's state is when it last ran, or "unknown" if it never has.
        assertEquals(ServiceCall("scene", "turn_on", "scene.movie"), tapAction("scene.movie", "unknown"))
        assertEquals(ServiceCall("script", "turn_on", "script.goodnight"), tapAction("script.goodnight", "off"))
        assertEquals(ServiceCall("button", "press", "button.restart"), tapAction("button.restart", "2026-01-01T00:00:00+00:00"))
        assertEquals(ServiceCall("input_button", "press", "input_button.bell"), tapAction("input_button.bell", "unknown"))
    }

    @Test
    fun `unavailable devices and unsupported entities do nothing`() {
        assertNull(tapAction("light.kitchen", "unavailable"))
        assertNull(tapAction("switch.porch", "unknown"))
        assertNull(tapAction("lock.front_door", "locked"))
    }

    @Test
    fun `statuses`() {
        assertEquals(Status("On", isOn = true), statusOf(EntityKind.Light, "on"))
        assertEquals(Status("Off", isOn = false), statusOf(EntityKind.Switch, "off"))
        assertEquals(Status.Unavailable, statusOf(EntityKind.Fan, "unavailable"))
        assertEquals(Status("Closed"), statusOf(EntityKind.Cover, "closed"))
        assertEquals(Status("Run", isAction = true), statusOf(EntityKind.Scene, "unknown"))
        assertEquals(Status("Press", isAction = true), statusOf(EntityKind.Button, "unavailable"))
    }

    @Test
    fun `expected states after a tap`() {
        assertEquals("on", expectedState(ServiceCall("light", "turn_on", "light.a")))
        assertEquals("off", expectedState(ServiceCall("switch", "turn_off", "switch.a")))
        assertEquals("opening", expectedState(ServiceCall("cover", "open_cover", "cover.a")))
        assertNull(expectedState(ServiceCall("scene", "turn_on", "scene.a")))
        assertNull(expectedState(ServiceCall("button", "press", "button.a")))
    }

    @Test
    fun `parses a list of states, including light groups`() {
        val body = """
            [
              {"entity_id": "light.downstairs", "state": "on",
               "attributes": {"friendly_name": "Downstairs", "entity_id": ["light.a", "light.b", "light.c"], "brightness": 200},
               "last_changed": "2026-10-16T08:00:00+00:00"},
              {"entity_id": "switch.porch", "state": "off", "attributes": {}},
              {"entity_id": "sensor.temp", "state": "21.5", "attributes": {"friendly_name": "Temperature"}},
              {"state": "on"}
            ]
        """.trimIndent()
        val entities = parseStates(body)
        assertEquals(
            listOf(
                Entity("light.downstairs", "on", "Downstairs", memberCount = 3),
                Entity("switch.porch", "off", "switch.porch"),
                Entity("sensor.temp", "21.5", "Temperature"),
            ),
            entities,
        )
        assertEquals("Group of 3", describe(entities[0]))
        assertNull(describe(entities[1]))
    }

    @Test
    fun `parses a single state`() {
        val body = """{"entity_id": "light.kitchen", "state": "off", "attributes": {"friendly_name": "Kitchen"}}"""
        assertEquals(listOf(Entity("light.kitchen", "off", "Kitchen")), parseStates(body))
    }

    @Test
    fun `picker groups by kind in order, alphabetically, without unsupported entities`() {
        val groups = groupForPicker(
            listOf(
                Entity("scene.b", "unknown", "b scene"),
                Entity("light.z", "on", "Zebra"),
                Entity("sensor.t", "1", "Temp"),
                Entity("light.a", "on", "apple"),
            ),
        )
        assertEquals(listOf(EntityKind.Light, EntityKind.Scene), groups.map { it.first })
        assertEquals(listOf("apple", "Zebra"), groups[0].second.map { it.name })
    }

    private val token = "eyJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJhYmMifQ.abcDEF123_-xyz"

    @Test
    fun `a QR code can hold just the token`() {
        assertEquals(SetupCode(address = null, token = token), parseSetupCode("  $token\n"))
    }

    @Test
    fun `a QR code can hold the address and the token, in either order`() {
        val expected = SetupCode(address = "http://192.168.1.20:8123", token = token)
        assertEquals(expected, parseSetupCode("http://192.168.1.20:8123 $token"))
        assertEquals(expected, parseSetupCode("$token\nhttp://192.168.1.20:8123/"))
    }

    @Test
    fun `a QR code without a token is refused`() {
        assertNull(parseSetupCode("https://example.com"))
        assertNull(parseSetupCode("hello"))
        assertNull(parseSetupCode(""))
    }

    private val thermostat = """
        {"entity_id": "climate.hall", "state": "heat",
         "attributes": {"friendly_name": "Hall", "hvac_modes": ["off", "heat", "cool", "heat_cool"],
           "current_temperature": 20.5, "temperature": 21, "hvac_action": "heating",
           "min_temp": 7, "max_temp": 35, "target_temp_step": 0.5}}
    """.trimIndent()

    @Test
    fun `parses a thermostat`() {
        val climate = parseStates(thermostat).single().climate
        assertEquals(
            Climate(
                mode = "heat",
                modes = listOf("off", "heat", "cool", "heat_cool"),
                current = 20.5,
                target = 21.0,
                action = "heating",
                min = 7.0,
                max = 35.0,
                step = 0.5,
            ),
            climate,
        )
        assertFalse(climate!!.isRange)
        assertNull(parseStates("""{"entity_id": "light.a", "state": "on"}""").single().climate)
    }

    @Test
    fun `a heat_cool thermostat has a range instead of one target`() {
        val body = """
            {"entity_id": "climate.hall", "state": "heat_cool",
             "attributes": {"temperature": null, "target_temp_low": 19, "target_temp_high": 24}}
        """.trimIndent()
        val climate = parseStates(body).single().climate!!
        assertTrue(climate.isRange)
        assertEquals(19.0, climate.targetLow)
        assertEquals(24.0, climate.targetHigh)
    }

    @Test
    fun `thermostat rows show the room temperature, or Off`() {
        val climate = Climate(mode = "heat", current = 20.5, target = 21.0)
        assertEquals(Status("20.5°"), statusOf(EntityKind.Climate, "heat", climate))
        assertEquals(Status("Off"), statusOf(EntityKind.Climate, "off", climate.copy(mode = "off")))
        assertEquals(Status("Cool"), statusOf(EntityKind.Climate, "cool", Climate(mode = "cool")))
        assertEquals(Status.Unavailable, statusOf(EntityKind.Climate, "unavailable", null))
    }

    @Test
    fun `tapping a thermostat row doesn't call anything`() {
        assertEquals(EntityKind.Climate, EntityKind.of("climate.hall"))
        assertNull(tapAction("climate.hall", "heat"))
    }

    @Test
    fun `temperature steps`() {
        assertEquals(0.5, temperatureStep(Climate("heat", step = 0.5), unit = "°F"))
        assertEquals(1.0, temperatureStep(Climate("heat"), unit = "°F"))
        assertEquals(0.5, temperatureStep(Climate("heat"), unit = "°C"))
        assertEquals(0.5, temperatureStep(Climate("heat"), unit = null))
    }

    @Test
    fun `nudging moves one step, snaps to the step and stays in range`() {
        assertEquals(21.5, nudgeTemperature(21.0, up = true, step = 0.5, min = 7.0, max = 35.0))
        assertEquals(20.5, nudgeTemperature(21.0, up = false, step = 0.5, min = 7.0, max = 35.0))
        assertEquals(21.5, nudgeTemperature(21.3, up = true, step = 0.5, min = null, max = null))
        assertEquals(21.0, nudgeTemperature(21.3, up = false, step = 0.5, min = null, max = null))
        assertEquals(35.0, nudgeTemperature(35.0, up = true, step = 0.5, min = 7.0, max = 35.0))
        assertEquals(7.0, nudgeTemperature(7.0, up = false, step = 0.5, min = 7.0, max = 35.0))
        assertEquals(70.0, nudgeTemperature(69.0, up = true, step = 1.0, min = 45.0, max = 95.0))
        assertEquals(21.2, nudgeTemperature(21.1, up = true, step = 0.1, min = null, max = null))
    }

    @Test
    fun `temperatures and labels`() {
        assertEquals("21°", formatTemperature(21.0))
        assertEquals("20.5°", formatTemperature(20.5))
        assertEquals("72°", formatTemperature(72.0))
        assertEquals("HEAT/COOL", modeLabel("heat_cool").uppercase())
        assertEquals("Fan only", modeLabel("fan_only"))
        assertEquals("Heating", actionLabel("heating"))
        assertNull(actionLabel("off"))
        assertNull(actionLabel(null))
    }

    @Test
    fun `thermostat service calls carry their value`() {
        assertEquals(
            ServiceCall("climate", "set_temperature", "climate.hall", mapOf("temperature" to JsonPrimitive(21.5))),
            setTemperatureCall("climate.hall", 21.5),
        )
        assertEquals(
            ServiceCall("climate", "set_hvac_mode", "climate.hall", mapOf("hvac_mode" to JsonPrimitive("cool"))),
            setModeCall("climate.hall", "cool"),
        )
    }
}
