package io.github.artcraftandroid.capcraft.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RoadmapCoreTests {

    @Test
    fun deflickerGainsSmoothSpikeAndStayBounded() {
        val lumas = doubleArrayOf(0.50, 0.50, 0.90, 0.50, 0.50)
        val gains = PoseFaceEngine.computeDeflickerGains(lumas)
        assertEquals(lumas.size, gains.size)
        // Bright flicker spike at index 2 should be attenuated (< 1.0)
        assertTrue("Expected gain < 1.0 for bright spike, got ${gains[2]}", gains[2] < 1.0)
        // All gains stay within safe clamped bounds [0.65, 1.45]
        gains.forEach { g ->
            assertTrue("Gain out of bounds: $g", g in 0.65..1.45)
        }
    }

    @Test
    fun angleAndMagnitudeComputesExpectedVector() {
        val (angleDeg, mag) = PoseFaceEngine.angleAndMagnitude(3.0, 4.0)
        assertEquals(5.0, mag, 1e-4)
        assertTrue(abs(angleDeg - 53.1301) < 0.01)

        val (zeroAngle, zeroMag) = PoseFaceEngine.angleAndMagnitude(0.0, 0.0)
        assertEquals(0.0, zeroAngle, 1e-6)
        assertEquals(0.0, zeroMag, 1e-6)
    }

    @Test
    fun agslShaderSupportsExpectedEffectFamilies() {
        assertTrue(AgslShaderEngine.supportsEffect("concat.bloom-glow"))
        assertTrue(AgslShaderEngine.supportsEffect("concat.chromatic-rgb"))
        assertTrue(AgslShaderEngine.supportsEffect("concat.ripple-wave"))
        assertTrue(AgslShaderEngine.supportsEffect("concat.kaleidoscope"))
        assertTrue(AgslShaderEngine.supportsEffect("concat.halftone"))
        assertTrue(AgslShaderEngine.supportsEffect("concat.vignette"))
        assertFalse(AgslShaderEngine.supportsEffect("concat.unknown-op"))
    }

    @Test
    fun rivePresetsExposeInteractiveStateMachinesAndInputs() {
        assertTrue(RiveEngine.PRESETS.size >= 4)
        assertTrue(RiveEngine.isPresetSource("rive.orb_reactive"))
        assertFalse(RiveEngine.isPresetSource("/sdcard/custom.riv"))

        val spec = RiveEngine.inspect("rive.orb_reactive")
        assertTrue(spec.artboardNames.contains("MainOrb"))
        assertTrue(spec.stateMachineNames.contains("OrbMachine"))
        assertTrue(spec.inputs.any { it.name == "active" && it.kind == RiveInputKind.BOOLEAN })
        assertTrue(spec.inputs.any { it.name == "energy" && it.kind == RiveInputKind.NUMBER })
        assertTrue(spec.inputs.any { it.name == "pulse" && it.kind == RiveInputKind.TRIGGER })
    }

    @Test
    fun easingCurvesStartAtZeroAndEndAtOne() {
        assertEquals(0.0, TimelineEngine.evaluateEase("spring", 0.0), 1e-6)
        assertEquals(1.0, TimelineEngine.evaluateEase("spring", 1.0), 1e-6)
        assertEquals(0.0, TimelineEngine.evaluateEase("bounce", 0.0), 1e-6)
        assertEquals(1.0, TimelineEngine.evaluateEase("bounce", 1.0), 1e-6)
        assertEquals(0.5, TimelineEngine.evaluateEase("linear", 0.5), 1e-6)
    }
}
