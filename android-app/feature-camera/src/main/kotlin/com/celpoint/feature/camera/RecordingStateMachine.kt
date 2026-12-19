package com.celpoint.feature.camera

import com.celpoint.core.common.model.CameraRecordingState
import com.celpoint.core.common.model.ThermalLevel

/**
 * Máquina de estados pura (JVM) para gravação híbrida:
 * - Respeita estado armado, ThermalLevel.CRITICAL, linger pós-evento e teto de duração de clipe.
 */
class RecordingStateMachine(
    private val sink: RecorderSink,
    private val lingerMs: Long = 15_000L,
    private val maxClipDurationMs: Long = 120_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    interface RecorderSink {
        fun startTimelapse()
        fun stopTimelapse()
        fun startEventClip(reason: String)
        fun stopEventClip()
    }

    @Volatile
    var state: CameraRecordingState = CameraRecordingState.STOPPED
        private set

    private var active = false
    private var armed = false
    private var thermalLevel = ThermalLevel.NORMAL
    private var clipStartedAtMs = 0L
    private var lastTriggerAtMs = 0L

    @Synchronized
    fun updateEnvironment(
        active: Boolean,
        armed: Boolean,
        thermalLevel: ThermalLevel
    ): CameraRecordingState {
        this.active = active
        this.armed = armed
        this.thermalLevel = thermalLevel

        if (!active) {
            stopCurrentIfAny()
            state = CameraRecordingState.STOPPED
            return state
        }

        if (thermalLevel == ThermalLevel.CRITICAL) {
            stopCurrentIfAny()
            state = CameraRecordingState.THERMAL_PAUSED
            return state
        }

        if (!armed) {
            stopCurrentIfAny()
            state = CameraRecordingState.STOPPED
            return state
        }

        // Ativa, armada e fora de alerta termico critico
        if (state == CameraRecordingState.STOPPED || state == CameraRecordingState.THERMAL_PAUSED) {
            sink.startTimelapse()
            state = CameraRecordingState.TIMELAPSE
        }
        return state
    }

    @Synchronized
    fun onTriggerDetected(reason: String): CameraRecordingState {
        if (!active || !armed || thermalLevel == ThermalLevel.CRITICAL) {
            return state
        }
        val t = nowMs()
        lastTriggerAtMs = t
        if (state == CameraRecordingState.TIMELAPSE || state == CameraRecordingState.STOPPED) {
            if (state == CameraRecordingState.TIMELAPSE) {
                sink.stopTimelapse()
            }
            clipStartedAtMs = t
            sink.startEventClip(reason)
            state = CameraRecordingState.RECORDING_EVENT
        }
        return state
    }

    @Synchronized
    fun tick(): CameraRecordingState {
        if (state != CameraRecordingState.RECORDING_EVENT) return state
        val t = nowMs()
        val lingerExpired = (t - lastTriggerAtMs) >= lingerMs
        val maxDurationReached = (t - clipStartedAtMs) >= maxClipDurationMs
        if (lingerExpired || maxDurationReached) {
            sink.stopEventClip()
            if (active && armed && thermalLevel != ThermalLevel.CRITICAL) {
                sink.startTimelapse()
                state = CameraRecordingState.TIMELAPSE
            } else {
                state = if (active && thermalLevel == ThermalLevel.CRITICAL) {
                    CameraRecordingState.THERMAL_PAUSED
                } else {
                    CameraRecordingState.STOPPED
                }
            }
        }
        return state
    }

    private fun stopCurrentIfAny() {
        when (state) {
            CameraRecordingState.TIMELAPSE -> sink.stopTimelapse()
            CameraRecordingState.RECORDING_EVENT -> sink.stopEventClip()
            CameraRecordingState.STOPPED, CameraRecordingState.THERMAL_PAUSED -> Unit
        }
    }
}
