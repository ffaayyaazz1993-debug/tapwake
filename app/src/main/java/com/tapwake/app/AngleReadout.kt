package com.tapwake.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Live angle readout for the Raise-to-Wake calibration card.
 *
 * The wake engine keeps running independently (screen-off detector); this
 * snapshot is only for the in-app calibration display and is throttled by the
 * engine so the UI does not redraw on every sensor event.
 */
data class AngleReadout(
    val pitchDeg: Float,
    val rollDeg: Float,
    val tiltDeg: Float,
    val thresholdDeg: Float,
)

object AngleReadoutState {
    private val _readout = MutableStateFlow<AngleReadout?>(null)
    val readout: StateFlow<AngleReadout?> = _readout

    fun update(pitchDeg: Float, rollDeg: Float, tiltDeg: Float, thresholdDeg: Float) {
        _readout.value = AngleReadout(pitchDeg, rollDeg, tiltDeg, thresholdDeg)
    }

    fun clear() {
        _readout.value = null
    }
}