package ru.bkphenix.core.anchor

import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.model.PositionObservation
import ru.bkphenix.core.model.PositionSource
import ru.bkphenix.core.track.MotionMode
import kotlin.math.sqrt

/** Состояние якоря пользователя. */
public enum class AnchorState {
    /** Якорь не задан: приложение предупреждает пользователя. */
    NO_ANCHOR,

    /** Якорь задан человеком и согласуется с решением. */
    HUMAN_ANCHOR,

    /** Решение противоречит якорю. Якорь не переписывается, пользователь получает предупреждение. */
    ANCHOR_CONFLICT,
}

/** Режим задания якоря. */
public enum class AnchorMode { MANUAL, AUTOMATIC }

/** Точка, заданная или подтверждённая человеком. */
public data class Anchor(
    val point: GeoPoint,
    val accuracyM: Double,
    val timestampMillis: Long,
    val mode: AnchorMode = AnchorMode.MANUAL,
    /** Для автоякоря: по каким источникам он поставлен. */
    val basis: String? = null,
) {
    val isAuto: Boolean get() = mode == AnchorMode.AUTOMATIC
    init {
        require(accuracyM > 0.0) { "Погрешность якоря должна быть положительной" }
    }
}

/** Насколько якорь ещё годится как опора. */
public enum class AnchorFreshness(public val label: String) {
    ACTUAL("Якорь актуален"),
    CAN_UPDATE("Якорь можно обновить"),
    MUST_UPDATE("Якорь нужно обновить"),
}

public data class AnchorEvaluation(
    val state: AnchorState,
    val anchor: Anchor?,
    /** Расстояние от положения по якорю до решения других источников, метры. */
    val deviationM: Double?,
    /** Допустимое отклонение с учётом погрешностей и возможного перемещения, метры. */
    val allowedDeviationM: Double?,
    val message: String,
    val freshness: AnchorFreshness? = null,
    /** Положение по якорю: исходная точка + перемещение, подтверждённое согласованными источниками. */
    val propagatedPoint: GeoPoint? = null,
    /** Накопленная погрешность положения по якорю (1σ), метры. */
    val propagatedSigmaM: Double? = null,
    val ageSeconds: Double? = null,
    /** Путь от якоря, метры. */
    val traveledM: Double? = null,
    /** Почему якорь можно или нужно обновить. */
    val freshnessReason: String? = null,
    /** Последний якорь, поставленный человеком (сохраняется при автопродлении). */
    val lastHumanAnchor: Anchor? = null,
    /** Сколько раз якорь продлён автоматически с последнего ручного. */
    val autoRenewals: Int = 0,
    /**
     * Предложение поставить (подтвердить) якорь здесь: остановка с точной позицией без подозрения на подмену,
     * а текущий якорь автоматический или устарел. Подтверждённое человеком — ручной якорь (доверенный).
     */
    val suggestion: GeoPoint? = null,
)

/**
 * Якорь — исходная точка с растущей неопределённостью (0.6.1).
 *
 * Положение по якорю P = якорь + перемещение. Пока решение других источников согласуется с P (≤ gateSigma·√(σP² + σe²)),
 * P следует за ним, а σP растёт: `σP = √(σa² + (kт·t)² + (kп·путь)²)`. Если источников нет, σP растёт ещё на
 * maxSpeed·Δt (неизвестное перемещение). Расхождение больше допуска — конфликт: якорь не переписывается.
 *
 * Пороги свежести: «можно обновить» — σP больше σ согласованных источников (они точнее якоря) или прошло 30 мин;
 * «нужно обновить» — конфликт с источниками, σP > 300 м или прошло 2 ч. Устаревший якорь не приоритетен
 * и не отсеивает другие источники (см. [isPriority]).
 */
public class AnchorManager(
    private val gateSigma: Double = 3.0,
    private var maxSpeedMps: Double = WALK_MAX_SPEED_MPS,
) {
    /**
     * Режим движения. Во всех режимах якорь продлевается сам (автоякорь) на остановках и при доверенных
     * позициях; первый якорь всегда ставит человек. Режим задаёт предельную скорость, с которой растёт σ якоря:
     * пешком 3 м/с, в «Авто» и «Без привязки» — 50 м/с (без привязки может быть и машина).
     */
    public var motionMode: MotionMode = MotionMode.WALK
        set(value) {
            field = value
            maxSpeedMps = when (value) {
                MotionMode.WALK -> WALK_MAX_SPEED_MPS
                MotionMode.SCOOTER -> SCOOTER_MAX_SPEED_MPS
                MotionMode.CAR, MotionMode.NONE -> CAR_MAX_SPEED_MPS
            }
        }
    public var lastHumanAnchor: Anchor? = null
        private set
    private var autoRenewals = 0
    private var trustedStreak = 0
    private val recent = ArrayDeque<Pair<Long, GeoPoint>>()
    public var anchor: Anchor? = null
        private set
    private var point: GeoPoint? = null
    private var unknownMotionM = 0.0
    private var traveledM = 0.0
    private var lastMillis = 0L
    private var last: AnchorEvaluation? = null
    private var conflictStreak = 0
    private var conflictWithQuorum = false
    private var suggestion: GeoPoint? = null
    private var followedWithoutQuorumM = 0.0
    private var calmStreak = 0
    private var suggestionSigma = 0.0
    private var suggestionsMutedUntil = Long.MIN_VALUE

    /** Якорь доверенный: поставлен или подтверждён человеком (требование к продукту, 0.8.1). */
    public val isTrusted: Boolean get() = anchor?.isAuto == false

    public fun setAnchor(anchor: Anchor) {
        if (!anchor.isAuto) { lastHumanAnchor = anchor; autoRenewals = 0 } else autoRenewals++
        trustedStreak = 0
        this.anchor = anchor
        point = anchor.point
        unknownMotionM = 0.0
        traveledM = 0.0
        followedWithoutQuorumM = 0.0
        lastMillis = anchor.timestampMillis
        last = null
        suggestion = null
    }

    /** Человек подтвердил предложенную точку: она становится ручным (доверенным) якорем. */
    public fun confirmSuggestion(nowMillis: Long): Boolean {
        val p = suggestion ?: return false
        setAnchor(Anchor(p, suggestionSigma.coerceAtLeast(MIN_CONFIRMED_ACCURACY_M), nowMillis, AnchorMode.MANUAL, "подтверждено на остановке"))
        return true
    }

    /** «Позже»: предложения не показываются [SUGGESTION_MUTE_MS]. */
    public fun dismissSuggestion(nowMillis: Long) {
        suggestion = null
        suggestionsMutedUntil = nowMillis + SUGGESTION_MUTE_MS
    }

    private fun sigma(a: Anchor, nowMillis: Long): Double {
        val t = ((nowMillis - a.timestampMillis).coerceAtLeast(0)) / 1000.0
        val growth = TIME_SIGMA_MPS * t
        val path = PATH_SIGMA_FRACTION * traveledM
        val gap = unknownMotionM + maxSpeedMps * ((nowMillis - lastMillis).coerceAtLeast(0) / 1000.0)
        return sqrt(a.accuracyM * a.accuracyM + growth * growth + path * path + gap * gap)
    }

    /**
     * Приоритет в компараторе. Свежий конфликт якорь выигрывает (защита от подмены). Но если ≥ [CONFLICT_EPOCHS]
     * эпох подряд с ним расходятся источники с кворумом, или якорь устарел по σ/возрасту, приоритет снимается:
     * старый якорь не должен отсеивать всё и замораживать позицию.
     */
    public val isPriority: Boolean get() = when {
        last?.state == AnchorState.ANCHOR_CONFLICT -> !(conflictWithQuorum && conflictStreak >= CONFLICT_EPOCHS)
        else -> last?.freshness != AnchorFreshness.MUST_UPDATE
    }

    /** Якорь как наблюдение: положение по якорю с накопленной σ. null — якоря нет или он устарел по σ/возрасту. */
    public fun observation(nowMillis: Long): PositionObservation? {
        val a = anchor ?: return null
        if (last?.freshness == AnchorFreshness.MUST_UPDATE && last?.state != AnchorState.ANCHOR_CONFLICT) return null
        val s = sigma(a, nowMillis)
        // Якорь с большой σ — лишь область «где-то здесь»: он ограничивает решение, но не голосует в кворум
        // как независимое подтверждение (иначе ГНСС внутри круга в километры получала бы «Надёжно»).
        // Автоякорь без подтверждения человеком — тоже не голос: его поставили сами источники.
        // Доверенный якорь, ушедший за оценкой без кворума дальше [TRUSTED_VOTE_MAX_PATH_M], стоит уже не там, где
        // подтвердил человек, а там, куда его привела ГНСС: такой якорь не голосует как независимый (решение
        // владельца 15.11.2026 после прогулки 14.11, когда якорь ушёл за ошибочным фиксом и «перевесил» верную ГНСС).
        val drifted = followedWithoutQuorumM > TRUSTED_VOTE_MAX_PATH_M
        return PositionObservation(PositionSource.LANDMARK, point ?: a.point, s, nowMillis, gnssDerived = s > STRONG_MAX_SIGMA_M || a.isAuto || drifted)
    }

    public fun clear() {
        anchor = null
        point = null
        last = null
        lastHumanAnchor = null
        autoRenewals = 0
        suggestion = null
    }

    /** Стоим: за последние [STOP_WINDOW_MS] смещение решения меньше [STOP_RADIUS_M]. */
    private fun stationary(nowMillis: Long): Boolean {
        val first = recent.firstOrNull() ?: return false
        if (nowMillis - first.first < STOP_WINDOW_MS * 0.8) return false
        return recent.all { it.second.distanceTo(recent.last().second) < STOP_RADIUS_M }
    }

    /**
     * Автоякорь (во всех режимах, только после ручного): на остановке или после [TRUSTED_EPOCHS] эпох подряд
     * доверенных позиций — в обоих случаях только при кворуме независимых источников без якоря и малой σ. При подозрении на подмену — никогда:
     * автоякорь не может подтвердить сам себя.
     */
    private fun maybeAutoRenew(
        estimate: GeoPoint?, sigma: Double?, nowMillis: Long, quorum: Boolean, spoofSuspected: Boolean, agreeing: String?,
    ) {
        if (estimate == null || sigma == null || spoofSuspected) { trustedStreak = 0; suggestion = null; return }
        recent.addLast(nowMillis to estimate)
        while (recent.isNotEmpty() && nowMillis - recent.first().first > STOP_WINDOW_MS) recent.removeFirst()
        val good = sigma <= AUTO_MAX_SIGMA_M && last?.state != AnchorState.ANCHOR_CONFLICT
        trustedStreak = if (good && quorum) trustedStreak + 1 else 0
        val stopped = good && stationary(nowMillis)
        // Предложение человеку: остановка, точная позиция, подмены нет, а якоря нет, он автоматический или не актуален.
        val current = anchor
        val wantsHuman = current == null || current.isAuto || last?.freshness != AnchorFreshness.ACTUAL
        suggestion = if (stopped && wantsHuman && nowMillis > suggestionsMutedUntil) estimate else null
        suggestionSigma = sigma
        // Автоякорь — только после ручного: первый якорь всегда ставит (подтверждает) человек.
        if (lastHumanAnchor == null) return
        val a = current ?: return
        val age = nowMillis - a.timestampMillis
        // И на остановке — только при кворуме без якоря: иначе неподвижная ГНСС сама переставляла якорь (храповик увода).
        val stop = stopped && quorum
        val due = age >= AUTO_MIN_INTERVAL_MS || last?.freshness != AnchorFreshness.ACTUAL
        if (!due) return
        // Доверенный (ручной) якорь слабым автоякорем заменяется, только когда он устарел окончательно.
        if (!a.isAuto && last?.freshness != AnchorFreshness.MUST_UPDATE) return
        val reason = when {
            stop -> "остановка"
            trustedStreak >= TRUSTED_EPOCHS -> "доверенные позиции"
            else -> return
        }
        setAnchor(
            Anchor(estimate, (sigma * AUTO_SIGMA_FACTOR).coerceAtLeast(AUTO_MIN_ACCURACY_M), nowMillis, AnchorMode.AUTOMATIC,
                "$reason; ${agreeing ?: "источники"}"),
        )
    }

    /** @param sourcesHaveQuorum решение без якоря подтверждено кворумом независимых источников. */
    public fun evaluate(
        estimate: GeoPoint?,
        estimateAccuracyM: Double?,
        nowMillis: Long,
        sourcesHaveQuorum: Boolean = false,
        spoofSuspected: Boolean = false,
        agreeingSources: String? = null,
        integrityCalm: Boolean = !spoofSuspected,
    ): AnchorEvaluation {
        calmStreak = if (integrityCalm) calmStreak + 1 else 0
        maybeAutoRenew(estimate, estimateAccuracyM, nowMillis, sourcesHaveQuorum, spoofSuspected, agreeingSources)
        return evaluateInner(estimate, estimateAccuracyM, nowMillis, sourcesHaveQuorum, spoofSuspected)
            .copy(lastHumanAnchor = lastHumanAnchor, autoRenewals = autoRenewals, suggestion = suggestion).also { last = it }
    }

    private fun evaluateInner(
        estimate: GeoPoint?,
        estimateAccuracyM: Double?,
        nowMillis: Long,
        sourcesHaveQuorum: Boolean,
        spoofSuspected: Boolean = false,
    ): AnchorEvaluation {
        val a = anchor ?: return AnchorEvaluation(
            AnchorState.NO_ANCHOR, null, null, null,
            "Якорь не задан: подтвердите начальную точку",
        ).also { last = it }
        val p = point ?: a.point
        val ageS = ((nowMillis - a.timestampMillis).coerceAtLeast(0)) / 1000.0
        val sigmaP = sigma(a, nowMillis)
        if (estimate == null || estimateAccuracyM == null) {
            val freshness = freshness(sigmaP, null, ageS, conflict = false)
            return AnchorEvaluation(
                AnchorState.HUMAN_ANCHOR, a, null, null, "Других источников нет: положение по якорю, σ ${sigmaP.toInt()} м",
                freshness.first, p, sigmaP, ageS, traveledM, freshness.second,
            ).also { last = it }
        }
        val allowed = gateSigma * sqrt(sigmaP * sigmaP + estimateAccuracyM * estimateAccuracyM)
        val deviation = p.distanceTo(estimate)
        // Гистерезис конфликта: вход по полному допуску, выход — только ближе [CONFLICT_CLEAR_FACTOR]·допуск.
        val conflictGate = if (last?.state == AnchorState.ANCHOR_CONFLICT) allowed * CONFLICT_CLEAR_FACTOR else allowed
        val conflict = deviation > conflictGate
        conflictStreak = if (conflict) conflictStreak + 1 else 0
        conflictWithQuorum = conflict && sourcesHaveQuorum
        // Доверенный якорь (требование к продукту, 0.8.1) следует за точной оценкой и без кворума: человек подтвердил
        // точку, а согласие с ней — второй голос. В 0.8 якорь стоял на месте без кворума, σ росла 50 м/с, и уже через
        // секунды он «не подтверждал» ничего (поездки 08.11: якорь 25 мин и 34 км «нужно обновить»). При подозрении на
        // подмену и при конфликте якорь не идёт; σ растёт на 3 % пути — плавный увод не утащит его далеко.
        // Без кворума — не дальше [TRUSTED_FOLLOW_MAX_PATH_M] от подтверждённой точки: дальше якорь стоит, его σ растёт,
        // и на остановке приложение предлагает подтвердить новую точку (увод одной ГНСС не утащит якорь дальше).
        // С 0.8.3 — только после [TRUSTED_FOLLOW_CALM_EPOCHS] эпох без тревог: первые фиксы после восстановления приёма
        // бывают смещены на сотни метров при заявленной σ 3 м (прогулка 14.11.2026, 18:09).
        val trustedFollow = isTrusted && !spoofSuspected && calmStreak >= TRUSTED_FOLLOW_CALM_EPOCHS &&
            estimateAccuracyM <= TRUSTED_FOLLOW_MAX_SIGMA_M &&
            followedWithoutQuorumM + deviation <= TRUSTED_FOLLOW_MAX_PATH_M
        if (!conflict && (sourcesHaveQuorum || trustedFollow)) {
            // Перемещение подтверждено кворумом независимых источников или доверенным якорем: положение следует.
            traveledM += deviation
            followedWithoutQuorumM = if (sourcesHaveQuorum) 0.0 else followedWithoutQuorumM + deviation
            point = estimate
            unknownMotionM = 0.0
        } else if (!conflict) {
            // Без кворума якорь за оценкой не идёт (аудит 07.11.2026): иначе он становился эхом ГНСС и
            // голосовал как «человек» за саму ГНСС, а плавный увод тянул его за собой. Якорь остаётся на
            // месте, его σ растёт с предельной скоростью режима — честная область, где может быть человек.
            unknownMotionM += maxSpeedMps * ((nowMillis - lastMillis).coerceAtLeast(0) / 1000.0)
        } else {
            unknownMotionM += maxSpeedMps * ((nowMillis - lastMillis).coerceAtLeast(0) / 1000.0)
        }
        lastMillis = nowMillis
        val sigmaNow = sigma(a, nowMillis)
        val freshness = freshness(sigmaNow, estimateAccuracyM, ageS, conflict)
        return if (conflict) {
            AnchorEvaluation(
                AnchorState.ANCHOR_CONFLICT, a, deviation, allowed,
                "Решение отклоняется от положения по якорю на ${deviation.toInt()} м (допустимо ${allowed.toInt()} м)",
                freshness.first, p, sigmaNow, ageS, traveledM, freshness.second,
            )
        } else {
            AnchorEvaluation(
                AnchorState.HUMAN_ANCHOR, a, deviation, allowed, "Решение согласуется с якорем",
                freshness.first, point, sigmaNow, ageS, traveledM, freshness.second,
            )
        }.also { last = it }
    }

    private fun freshness(sigmaP: Double, sourcesSigma: Double?, ageS: Double, conflict: Boolean): Pair<AnchorFreshness, String?> = when {
        conflict -> AnchorFreshness.MUST_UPDATE to "согласованные источники расходятся с положением по якорю"
        sigmaP > MUST_UPDATE_SIGMA_M -> AnchorFreshness.MUST_UPDATE to "накопленная погрешность ${sigmaP.toInt()} м > ${MUST_UPDATE_SIGMA_M.toInt()} м"
        ageS > MUST_UPDATE_AGE_S -> AnchorFreshness.MUST_UPDATE to "якорю больше ${(MUST_UPDATE_AGE_S / 3600).toInt()} ч"
        sourcesSigma != null && sigmaP > sourcesSigma * 2 && sigmaP > CAN_UPDATE_MIN_SIGMA_M ->
            AnchorFreshness.CAN_UPDATE to "источники точнее якоря: σ ${sourcesSigma.toInt()} м против ${sigmaP.toInt()} м"
        ageS > CAN_UPDATE_AGE_S -> AnchorFreshness.CAN_UPDATE to "якорю больше ${(CAN_UPDATE_AGE_S / 60).toInt()} мин"
        else -> AnchorFreshness.ACTUAL to null
    }

    public companion object {
        public const val WALK_MAX_SPEED_MPS: Double = 3.0
        public const val SCOOTER_MAX_SPEED_MPS: Double = 8.0
        public const val CAR_MAX_SPEED_MPS: Double = 50.0
        /** Рост σ со временем, м/с: дрейф опоры без новых сведений. */
        public const val TIME_SIGMA_MPS: Double = 0.02
        /** Рост σ с путём: 3 % пройденного. */
        public const val PATH_SIGMA_FRACTION: Double = 0.03
        public const val CAN_UPDATE_MIN_SIGMA_M: Double = 30.0
        public const val MUST_UPDATE_SIGMA_M: Double = 300.0
        public const val CAN_UPDATE_AGE_S: Double = 30 * 60.0
        public const val MUST_UPDATE_AGE_S: Double = 2 * 3600.0
        /** Эпох подряд конфликта с кворумом источников, после которых якорь теряет приоритет. */
        public const val CONFLICT_EPOCHS: Int = 10
        public const val STOP_WINDOW_MS: Long = 10_000
        public const val STOP_RADIUS_M: Double = 5.0
        public const val TRUSTED_EPOCHS: Int = 30
        public const val AUTO_MIN_INTERVAL_MS: Long = 2 * 60_000
        public const val AUTO_MAX_SIGMA_M: Double = 15.0
        /** Автоякорь весит меньше ручного: σ решения ×2, не меньше 10 м. */
        public const val AUTO_SIGMA_FACTOR: Double = 2.0
        public const val AUTO_MIN_ACCURACY_M: Double = 10.0
        /** σ якоря, до которой он засчитывается в кворум как независимое подтверждение «Человек», м. */
        public const val STRONG_MAX_SIGMA_M: Double = 100.0
        /** Доверенный якорь следует за оценкой без кворума, если её σ не больше, м. */
        public const val TRUSTED_FOLLOW_MAX_SIGMA_M: Double = 30.0

        /** Сколько эпох подряд без тревог целостности нужно, чтобы доверенный якорь пошёл за оценкой без кворума. */
        public const val TRUSTED_FOLLOW_CALM_EPOCHS: Int = 10

        /** Дальше этого пути без кворума доверенный якорь перестаёт быть независимым голосом, м. */
        public const val TRUSTED_VOTE_MAX_PATH_M: Double = 50.0
        /** Сколько доверенный якорь может пройти за оценкой без кворума, м. */
        public const val TRUSTED_FOLLOW_MAX_PATH_M: Double = 300.0
        /** Подтверждённая на остановке точка весит не меньше, м. */
        public const val MIN_CONFIRMED_ACCURACY_M: Double = 5.0
        public const val SUGGESTION_MUTE_MS: Long = 10 * 60_000L
        /** После конфликта якорь снова согласован только внутри этой доли допуска. */
        public const val CONFLICT_CLEAR_FACTOR: Double = 0.85
    }
}
