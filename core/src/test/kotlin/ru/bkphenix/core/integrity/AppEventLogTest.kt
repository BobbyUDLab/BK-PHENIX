package ru.bkphenix.core.integrity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AppEventLogTest {
    @Test
    fun `лента хранит последние события и не дублирует повтор`() {
        val log = AppEventLog(limit = 3)
        log.add(1, "integrity", "OK")
        log.add(2, "integrity", "OK")
        log.add(3, "anchor", "подтверждён")
        log.add(4, "mode", "предложен самокат")
        log.add(5, "upload", "выгружено")
        assertEquals(listOf("подтверждён", "предложен самокат", "выгружено"), log.events.map { it.message })
    }
}
