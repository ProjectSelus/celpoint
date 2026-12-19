package com.celpoint.feature.camera

import com.celpoint.core.common.model.CameraRecordingState
import com.celpoint.core.common.model.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingStateMachineTest {
    @Test
    fun transitionsRespectArmedThermalLingerAndMaxDuration() {
        var clock = 1_000L
        val actions = mutableListOf<String>()
        val sink = object : RecordingStateMachine.RecorderSink {
            override fun startTimelapse() { actions += "startTimelapse" }
            override fun stopTimelapse() { actions += "stopTimelapse" }
            override fun startEventClip(reason: String) { actions += "startClip:$reason" }
            override fun stopEventClip() { actions += "stopClip" }
        }
        val fsm = RecordingStateMachine(sink, lingerMs = 5_000L, maxClipDurationMs = 15_000L) { clock }

        assertEquals(CameraRecordingState.STOPPED, fsm.updateEnvironment(active = true, armed = false, ThermalLevel.NORMAL))
        assertEquals(CameraRecordingState.TIMELAPSE, fsm.updateEnvironment(active = true, armed = true, ThermalLevel.NORMAL))

        assertEquals(CameraRecordingState.RECORDING_EVENT, fsm.onTriggerDetected("person"))
        clock += 3_000L
        assertEquals(CameraRecordingState.RECORDING_EVENT, fsm.tick())
        clock += 2_500L // > 5000ms linger
        assertEquals(CameraRecordingState.TIMELAPSE, fsm.tick())

        // Thermal critical suspende gravação imediatamente
        assertEquals(CameraRecordingState.RECORDING_EVENT, fsm.onTriggerDetected("motion"))
        assertEquals(CameraRecordingState.THERMAL_PAUSED, fsm.updateEnvironment(active = true, armed = true, ThermalLevel.CRITICAL))

        // Gatilho enquanto CRITICAL/desarmada é ignorado
        assertEquals(CameraRecordingState.THERMAL_PAUSED, fsm.onTriggerDetected("person"))

        // Recupera para NORMAL e valida teto maxClipDurationMs (15s) mesmo com gatilhos continuos
        assertEquals(CameraRecordingState.TIMELAPSE, fsm.updateEnvironment(active = true, armed = true, ThermalLevel.NORMAL))
        assertEquals(CameraRecordingState.RECORDING_EVENT, fsm.onTriggerDetected("person"))
        repeat(4) {
            clock += 4_000L
            fsm.onTriggerDetected("person")
            fsm.tick()
        }
        assertEquals(CameraRecordingState.TIMELAPSE, fsm.state)

        assertEquals(listOf(
            "startTimelapse",
            "stopTimelapse", "startClip:person",
            "stopClip", "startTimelapse",
            "stopTimelapse", "startClip:motion",
            "stopClip",
            "startTimelapse",
            "stopTimelapse", "startClip:person",
            "stopClip", "startTimelapse"
        ), actions)
    }
}
