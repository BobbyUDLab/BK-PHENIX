package ru.bkphenix.core.track

/**
 * Предложение сменить режим движения. Приложение **никогда** не переключает режим само:
 * человек принимает или отклоняет предложение.
 */
public data class MotionModeSuggestion(
    val suggested: MotionMode,
    val current: MotionMode,
    val reason: String,
)

/**
 * Распознавание режима по скорости и датчикам для трёх режимов: пешком, самокат, авто.
 * «Без привязки» не предлагается и не угадывается.
 *
 * Пороги с гистерезисом и выдержкой, чтобы краткий разгон или остановка не дёргали подсказку.
 */
public class MotionModeSuggester(
    private val holdMillis: Long = HOLD_MILLIS,
    private val cooldownMillis: Long = COOLDOWN_MILLIS,
) {
    private var candidate: MotionMode? = null
    private var candidateSince = 0L
    private var dismissed: MotionMode? = null
    private var dismissedUntil = 0L
    private var lastSuggestion: MotionModeSuggestion? = null

    public val suggestion: MotionModeSuggestion? get() = lastSuggestion

    /**
     * @param speedMps скорость итога или ГНСС, м/с; null — скорости нет, предложение не строится.
     * @param walking датчики видят регулярную ходьбу.
     */
    public fun update(
        nowMillis: Long,
        current: MotionMode,
        speedMps: Double?,
        walking: Boolean,
        steps: Int = 0,
    ): MotionModeSuggestion? {
        if (nowMillis < dismissedUntil && dismissed != null) {
            lastSuggestion = null
            return null
        }
        val guessed = classify(speedMps, walking, steps) ?: run {
            candidate = null
            lastSuggestion = null
            return null
        }
        if (guessed == current || current == MotionMode.NONE && guessed == MotionMode.NONE) {
            candidate = null
            lastSuggestion = null
            return null
        }
        if (guessed != candidate) {
            candidate = guessed
            candidateSince = nowMillis
            lastSuggestion = null
            return null
        }
        if (nowMillis - candidateSince < holdMillis) {
            lastSuggestion = null
            return null
        }
        val reason = when (guessed) {
            MotionMode.WALK -> "датчики видят ходьбу, скорость пешеходная"
            MotionMode.SCOOTER -> "скорость как у самоката, шагов нет"
            MotionMode.CAR -> "скорость выше самоката, шагов нет"
            MotionMode.NONE -> return null
        }
        lastSuggestion = MotionModeSuggestion(guessed, current, reason)
        return lastSuggestion
    }

    /** Человек принял предложение: режим меняет вызывающий код, подсказка снимается. */
    public fun accept() {
        lastSuggestion = null
        candidate = null
        dismissed = null
        dismissedUntil = 0L
    }

    /** Человек отклонил: то же предложение не повторяется [cooldownMillis]. */
    public fun dismiss(nowMillis: Long) {
        dismissed = lastSuggestion?.suggested ?: candidate
        dismissedUntil = nowMillis + cooldownMillis
        lastSuggestion = null
        candidate = null
    }

    public fun reset() {
        candidate = null
        lastSuggestion = null
        dismissed = null
        dismissedUntil = 0L
    }

    private fun classify(speedMps: Double?, walking: Boolean, steps: Int): MotionMode? {
        val speed = speedMps ?: return null
        if (walking || (steps >= 8 && speed < WALK_MAX_MPS)) {
            return if (speed <= WALK_MAX_MPS) MotionMode.WALK else null
        }
        if (speed < STILL_MPS) return null
        if (speed <= SCOOTER_MAX_MPS) return MotionMode.SCOOTER
        if (speed >= CAR_MIN_MPS) return MotionMode.CAR
        return null
    }

    public companion object {
        public const val HOLD_MILLIS: Long = 8_000
        public const val COOLDOWN_MILLIS: Long = 60_000
        public const val STILL_MPS: Double = 0.8
        public const val WALK_MAX_MPS: Double = 2.6
        public const val SCOOTER_MAX_MPS: Double = 8.0
        public const val CAR_MIN_MPS: Double = 8.5
    }
}
