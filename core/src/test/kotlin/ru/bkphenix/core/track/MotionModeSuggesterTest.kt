package ru.bkphenix.core.track

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MotionModeSuggesterTest {
    @Test
    fun `пешком предлагает самокат только после выдержки и не переключает сам`() {
        val s = MotionModeSuggester(holdMillis = 8_000)
        repeat(7) { i ->
            assertNull(s.update(i * 1_000L, MotionMode.WALK, speedMps = 5.0, walking = false, steps = 0))
        }
        val suggestion = s.update(8_000, MotionMode.WALK, 5.0, walking = false, steps = 0)
        assertEquals(MotionMode.SCOOTER, suggestion!!.suggested)
        assertEquals(MotionMode.WALK, suggestion.current)
        s.accept()
        assertNull(s.suggestion)
    }

    @Test
    fun `ходьба не предлагает авто`() {
        val s = MotionModeSuggester(holdMillis = 1_000)
        assertNull(s.update(0, MotionMode.CAR, 1.4, walking = true, steps = 12))
        val suggestion = s.update(1_000, MotionMode.CAR, 1.4, walking = true, steps = 12)
        assertEquals(MotionMode.WALK, suggestion!!.suggested)
    }

    @Test
    fun `скорость машины предлагает авто`() {
        val s = MotionModeSuggester(holdMillis = 1_000)
        s.update(0, MotionMode.WALK, 15.0, walking = false)
        assertEquals(MotionMode.CAR, s.update(1_000, MotionMode.WALK, 15.0, walking = false)!!.suggested)
    }

    @Test
    fun `отказ не повторяет то же предложение до конца паузы`() {
        val s = MotionModeSuggester(holdMillis = 1_000, cooldownMillis = 10_000)
        s.update(0, MotionMode.WALK, 5.0, walking = false)
        s.update(1_000, MotionMode.WALK, 5.0, walking = false)
        s.dismiss(1_000)
        assertNull(s.update(2_000, MotionMode.WALK, 5.0, walking = false))
        assertNull(s.update(5_000, MotionMode.WALK, 5.0, walking = false))
        s.update(12_000, MotionMode.WALK, 5.0, walking = false)
        assertEquals(MotionMode.SCOOTER, s.update(13_000, MotionMode.WALK, 5.0, walking = false)!!.suggested)
    }

    @Test
    fun `тот же режим не предлагается`() {
        val s = MotionModeSuggester(holdMillis = 0)
        assertNull(s.update(0, MotionMode.SCOOTER, 5.0, walking = false))
        assertNull(s.update(1_000, MotionMode.SCOOTER, 5.0, walking = false))
    }
}

class NavigationStartGateTest {
    @Test
    fun `навигация только после старта или доверенного якоря`() {
        val gate = NavigationStartGate()
        assertFalse(gate.allowed(trustedAnchor = false))
        assertTrue(gate.allowed(trustedAnchor = true), "подтверждённый якорь открывает навигацию")
        gate.confirmStart()
        assertTrue(gate.allowed(trustedAnchor = false))
        gate.reset()
        assertFalse(gate.allowed(trustedAnchor = false))
    }
}
