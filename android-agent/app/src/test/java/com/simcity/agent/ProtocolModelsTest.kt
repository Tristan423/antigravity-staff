package com.simcity.agent

import com.simcity.agent.protocol.ActionExecutionStatus
import com.simcity.agent.protocol.AgentAction
import com.simcity.agent.protocol.CaptureOptions
import com.simcity.agent.protocol.GlobalActionKey
import com.simcity.agent.protocol.HealthResponse
import com.simcity.agent.protocol.LastActionResult
import com.simcity.agent.protocol.PROTOCOL_VERSION
import com.simcity.agent.protocol.ProtocolJson
import com.simcity.agent.protocol.ScreenInfo
import com.simcity.agent.protocol.TickMeta
import com.simcity.agent.protocol.TickResponse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolModelsTest {

    @Test
    fun healthResponseRoundTripMatchesSpec() {
        val raw = """{"status":"ok","protocol_version":"1.0"}"""
        val decoded = ProtocolJson.decodeFromString(HealthResponse.serializer(), raw)
        assertEquals("ok", decoded.status)
        assertEquals(PROTOCOL_VERSION, decoded.protocolVersion)

        val encoded = ProtocolJson.encodeToString(HealthResponse.serializer(), decoded)
        val obj = ProtocolJson.parseToJsonElement(encoded).jsonObject
        assertEquals("ok", obj["status"]?.jsonPrimitive?.content)
        assertEquals("1.0", obj["protocol_version"]?.jsonPrimitive?.content)
    }

    @Test
    fun tickMetaMatchesSection42Schema() {
        val raw = """
            {
              "protocol_version": "1.0",
              "device_id": "pixel-simcity-01",
              "seq_id": 1042,
              "timestamp_ms": 1765440000000,
              "screen": {
                "phys_w": 1080,
                "phys_h": 2400,
                "capture_w": 324,
                "capture_h": 720,
                "rotation": 90
              },
              "battery_pct": 82,
              "last_action_result": {
                "action_id": "act_9f82c1",
                "status": "OK",
                "executed_count": 2,
                "elapsed_ms": 940,
                "error_code": null
              }
            }
        """.trimIndent()

        val meta = ProtocolJson.decodeFromString(TickMeta.serializer(), raw)
        assertEquals("pixel-simcity-01", meta.deviceId)
        assertEquals(1042L, meta.seqId)
        assertEquals(ActionExecutionStatus.OK, meta.lastActionResult.status)
        assertNull(meta.lastActionResult.errorCode)

        val encoded = ProtocolJson.encodeToString(TickMeta.serializer(), meta)
        val reparsed = ProtocolJson.decodeFromString(TickMeta.serializer(), encoded)
        assertEquals(meta, reparsed)
    }

    @Test
    fun tickResponseMatchesSection43And44AllActionTypes() {
        val raw = """
            {
              "protocol_version": "1.0",
              "action_id": "act_9f82c2",
              "state_label": "PRODUCTION_PANEL",
              "actions": [
                {
                  "type": "BEZIER_DRAG",
                  "start": [0.22, 0.78],
                  "end": [0.51, 0.42],
                  "pickup_hold_ms": 70,
                  "duration_ms": 480,
                  "hover_hold_ms": 110,
                  "curvature": 0.12
                },
                {
                  "type": "WAIT",
                  "duration_ms": 350
                },
                {
                  "type": "TAP",
                  "pos": [0.89, 0.14],
                  "hold_ms": 60,
                  "jitter_px": 2.5
                },
                {
                  "type": "GLOBAL_ACTION",
                  "key": "BACK"
                },
                {
                  "type": "SLEEP",
                  "duration_ms": 60000,
                  "reason": "COOLDOWN"
                }
              ],
              "next_tick_delay_ms": 1200,
              "capture_options": {
                "webp_quality": 70,
                "max_side_px": 720,
                "roi": null
              }
            }
        """.trimIndent()

        val resp = ProtocolJson.decodeFromString(TickResponse.serializer(), raw)
        assertEquals("act_9f82c2", resp.actionId)
        assertEquals("PRODUCTION_PANEL", resp.stateLabel)
        assertEquals(5, resp.actions.size)
        assertTrue(resp.actions[0] is AgentAction.BezierDrag)
        assertTrue(resp.actions[1] is AgentAction.Wait)
        assertTrue(resp.actions[2] is AgentAction.Tap)
        assertEquals(AgentAction.GlobalAction(GlobalActionKey.BACK), resp.actions[3])
        assertEquals(AgentAction.Sleep(60000, "COOLDOWN"), resp.actions[4])

        val encoded = ProtocolJson.encodeToString(TickResponse.serializer(), resp)
        val root: JsonObject = ProtocolJson.parseToJsonElement(encoded).jsonObject
        val types = root["actions"]!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content }
        assertEquals(listOf("BEZIER_DRAG", "WAIT", "TAP", "GLOBAL_ACTION", "SLEEP"), types)
        assertEquals(resp, ProtocolJson.decodeFromString(TickResponse.serializer(), encoded))
    }

    @Test(expected = IllegalArgumentException::class)
    fun tapRejectsOutOfRangeNormalizedCoordinate() {
        AgentAction.Tap(pos = listOf(1.05f, 0.5f))
    }

    @Test(expected = IllegalArgumentException::class)
    fun screenInfoRejectsInvalidRotation() {
        ScreenInfo(physW = 1080, physH = 2400, captureW = 324, captureH = 720, rotation = 45)
    }

    @Test(expected = IllegalArgumentException::class)
    fun captureOptionsRejectsInvertedRoi() {
        CaptureOptions(roi = listOf(0.8f, 0.2f, 0.2f, 0.9f))
    }

    @Test
    fun firstTickWithNoneStatusValidates() {
        val meta = TickMeta(
            deviceId = "device-01",
            seqId = 0L,
            timestampMs = 1765440000000L,
            screen = ScreenInfo(1080, 2400, 324, 720, 0),
            batteryPct = 100,
            lastActionResult = LastActionResult(status = ActionExecutionStatus.NONE),
        )
        assertNull(meta.lastActionResult.actionId)
        assertEquals(0, meta.lastActionResult.executedCount)
    }
}
