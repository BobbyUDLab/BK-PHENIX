package ru.bkphenix.core.integrity

/**
 * Гистерезис итогового состояния целостности для уровней ниже тревоги: ухудшение принимается
 * сразу, улучшение — после [clearEpochs] спокойных эпох. Тревоги ([AlarmFilter.ALARM_STATES])
 * уже держатся своими фильтрами и здесь не задерживаются, чтобы не ломать проверки скачка и подмены.
 */
public class IntegrityHold(
    private val clearEpochs: Int = 3,
) {
    private var held: IntegrityReport? = null
    private var better = 0

    public fun filter(report: IntegrityReport): IntegrityReport {
        val current = held
        if (current == null || report.state in AlarmFilter.ALARM_STATES || current.state in AlarmFilter.ALARM_STATES) {
            held = report
            better = 0
            return report
        }
        if (report.state.ordinal >= current.state.ordinal) {
            held = report
            better = 0
            return report
        }
        better++
        if (better >= clearEpochs) {
            held = report
            better = 0
            return report
        }
        return IntegrityReport(
            current.state,
            (current.reasons + "состояние удерживается: ${report.state.description}").distinct(),
        )
    }

    public fun reset() {
        held = null
        better = 0
    }
}
