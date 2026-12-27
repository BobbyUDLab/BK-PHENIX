package ru.bkphenix.core

import ru.bkphenix.core.anchor.AnchorEvaluation
import ru.bkphenix.core.anchor.AnchorManager
import ru.bkphenix.core.anchor.AnchorState
import ru.bkphenix.core.compare.ComparisonResult
import ru.bkphenix.core.compare.PositionComparator
import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.gnss.DetectorKind
import ru.bkphenix.core.gnss.DetectorVerdict
import ru.bkphenix.core.gnss.GnssIntegrityProcessor
import ru.bkphenix.core.gnss.GnssIntegrityResult
import ru.bkphenix.core.gnss.NavigationSubframe
import ru.bkphenix.core.gnss.RawGnssEpoch
import ru.bkphenix.core.geo.ReportedAccuracy
import ru.bkphenix.core.gnss.RaimStatus
import ru.bkphenix.core.integrity.AlarmFilter
import ru.bkphenix.core.integrity.CompositeIntegrityEngine
import ru.bkphenix.core.integrity.ConsistencyIntegrityEngine
import ru.bkphenix.core.integrity.ContinuityMonitor
import ru.bkphenix.core.integrity.HammingIntegrityEngine
import ru.bkphenix.core.integrity.IntegrityContext
import ru.bkphenix.core.integrity.IntegrityEngine
import ru.bkphenix.core.integrity.IntegrityHold
import ru.bkphenix.core.integrity.IntegrityReport
import ru.bkphenix.core.integrity.IntegrityState
import ru.bkphenix.core.radio.CellOutlierFilter
import ru.bkphenix.core.track.MotionMode
import kotlin.math.max
import kotlin.math.sqrt
import ru.bkphenix.core.integrity.NavigationWord
import ru.bkphenix.core.model.PositionObservation
import ru.bkphenix.core.model.PositionSource
import ru.bkphenix.core.model.SourceGroup
import ru.bkphenix.core.model.TimeObservation

/** Итоговое решение одной эпохи. */
public data class PhenixSolution(
    val point: GeoPoint?,
    val accuracyM: Double?,
    val integrity: IntegrityReport,
    val anchor: AnchorEvaluation,
    val comparison: ComparisonResult,
    /** Контроль по сырым измерениям ГНСС, если они были в эпохе. */
    val gnss: GnssIntegrityResult? = null,
)

/**
 * Единый контур доверия: RAIM и детекторы подмены по сырым измерениям → контроль непрерывности → компаратор → контроль
 * целостности → проверка якорем. Собственное решение WLS идёт в компаратор как источник
 * [PositionSource.GNSS_WLS] той же группы, что и чип ([ru.bkphenix.core.model.SourceGroup.GNSS_SIGNAL]):
 * оно уточняет GNSS-голос, но никогда не считается независимым подтверждением чипа.
 */
public class PhenixCore(
    private val comparator: PositionComparator = PositionComparator(),
    private val integrityEngine: IntegrityEngine = CompositeIntegrityEngine(
        listOf(ConsistencyIntegrityEngine(), HammingIntegrityEngine()),
    ),
    public val anchorManager: AnchorManager = AnchorManager(),
    public val gnssProcessor: GnssIntegrityProcessor = GnssIntegrityProcessor(),
    public val continuity: ContinuityMonitor = ContinuityMonitor(),
    private val alarmFilter: AlarmFilter = AlarmFilter(),
    private val integrityHold: IntegrityHold = IntegrityHold(),
) {
    public var motionMode: MotionMode = MotionMode.WALK

    public fun reset() {
        continuity.reset()
        alarmFilter.reset()
        integrityHold.reset()
        comparator.reset()
    }

    public fun solve(
        observations: List<PositionObservation>,
        nowMillis: Long,
        navigationWords: List<NavigationWord> = emptyList(),
        timeObservations: List<TimeObservation> = emptyList(),
        rawGnss: RawGnssEpoch? = null,
        navigationSubframes: List<NavigationSubframe> = emptyList(),
        /**
         * GNSS признана подменённой внешней проверкой (грубая ошибка высоты, [ru.bkphenix.core.terrain.GrossAltitudeVeto]):
         * ни чип, ни собственное решение WLS в итог не идут. Сырые данные по-прежнему проверяются — для экрана «Спутники».
         */
        gnssVetoed: Boolean = false,
    ): PhenixSolution {
        val observations = if (gnssVetoed) observations.filterNot { SourceGroup.GNSS_SIGNAL in it.origin } else observations
        gnssProcessor.addSubframes(navigationSubframes)
        val words = navigationWords + navigationSubframes.flatMap { it.words }
        val gnss = rawGnss?.let { gnssProcessor.process(it, observations, timeObservations) }
        val wls = gnss?.ownSolution?.takeUnless { gnssVetoed }?.let {
            PositionObservation(PositionSource.GNSS_WLS, it.point, it.horizontalSigmaM.coerceAtLeast(MIN_WLS_SIGMA_M), nowMillis)
        }
        // Кинематика и непрерывность: скачок GNSS отсекается до компаратора.
        val continuityResult = continuity.check(observations + listOfNotNull(wls), nowMillis)
        val gnssKept = continuityResult.dropped.none { SourceGroup.GNSS_SIGNAL in it.origin } &&
            continuityResult.kept.any { SourceGroup.GNSS_SIGNAL in it.origin && it.source != PositionSource.NETWORK }
        val (keptAfterCells, cellOutliers) = CellOutlierFilter.rejectOutliers(
            continuityResult.kept, gnssContinuous = gnssKept,
        )
        // Якорь проверяется против решения без него, а в итоговом решении он решает спор групп.
        val unanchored = comparator.compare(keptAfterCells)
        val anchorObs = anchorManager.observation(nowMillis)
        // Только актуальный якорь решает спор групп; устаревший — обычный голос и никого не отсеивает
        // (0.5.1, авто: старый якорь с ростом σ 3 м/с отсеивал все источники, позиция замирала, трек не шёл).
        val compared = when {
            anchorObs == null -> unanchored
            anchorManager.isPriority -> comparator.compare(keptAfterCells, priority = anchorObs)
            else -> comparator.compare(keptAfterCells + anchorObs)
        }
        var comparison = compared.copy(rejected = compared.rejected + continuityResult.dropped)
        // При сырых данных время сверяет детектор NITZ с подробностями; общий движок его не дублирует.
        val timeForEngine = if (gnss != null) emptyList() else timeObservations
        var integrity = integrityEngine.evaluate(
            IntegrityContext(observations, comparison, words, timeForEngine),
        )
        // Тревоги по сырым данным (RAIM, детекторы) — через гистерезис: у домов одиночные эпохи FAULT обычны.
        // Расхождение с NITZ на секунды — сильный признак, без задержки.
        if (gnss != null) {
            val filtered = alarmFilter.filter(gnss.report)
            val nitz = gnss.detectors.any { it.kind == DetectorKind.NITZ_TIME && it.verdict == DetectorVerdict.ALERT }
            integrity = IntegrityReport.merge(listOf(integrity, if (nitz) gnss.report else filtered))
        }
        integrity = IntegrityReport.merge(listOf(integrity, continuityResult.report))
        if (cellOutliers.isNotEmpty()) {
            val gnssPoint = keptAfterCells.filter { SourceGroup.GNSS_SIGNAL in it.origin }.minByOrNull { it.accuracyM }?.point
            val dist = gnssPoint?.let { g -> cellOutliers.minOf { it.point.distanceTo(g) } } ?: 0.0
            integrity = IntegrityReport.merge(
                listOf(
                    integrity,
                    IntegrityReport(
                        IntegrityState.SUSPICIOUS,
                        listOf("Сотовая позиция в ${dist.toInt()} м от непрерывной ГНСС отброшена как ошибка базы"),
                    ),
                ),
            )
        }
        integrity = integrityHold.filter(integrity)
        val spoof = integrity.state == IntegrityState.SPOOFING_SUSPECTED
        val calm = integrity.state !in ALARM_STATES
        val anchor = anchorManager.evaluate(
            unanchored.estimate, unanchored.accuracyM, nowMillis, unanchored.hasQuorum, spoof,
            unanchored.accepted.map { it.source.displayName }.distinct().joinToString(", "),
            integrityCalm = calm,
        )
        if (anchor.state == AnchorState.ANCHOR_CONFLICT) {
            integrity = IntegrityReport.merge(
                listOf(integrity, IntegrityReport(IntegrityState.SPOOFING_SUSPECTED, listOf(anchor.message))),
            )
        }
        // При тревоге целостности не оставляем единственную, противоречащую сети GNSS/WLS-точку финальным ответом.
        // Сетевой провайдер не становится независимым подтверждением: используем его только как явно подозрительный fallback.
        val network = unanchored.rejected
            .filter { it.source == PositionSource.NETWORK }
            .maxByOrNull { it.timestampMillis }
        val gnssAccepted = unanchored.accepted.any { SourceGroup.GNSS_SIGNAL in it.origin }
        val networkDistance = network?.let { unanchored.estimate?.distanceTo(it.point) }
        // Сеть отстаёт на 5–20 с: в машине это сотни метров (поездка 04.11.2026 20:23 — 237 ложных
        // переключений на устаревшую сеть при пороге без учёта возраста). Подмена у Шереметьево — 13–20 км.
        val networkGate = if (network != null && unanchored.accuracyM != null) {
            val ageS = (nowMillis - network.timestampMillis).coerceAtLeast(0) / 1000.0
            max(NETWORK_MIN_GATE_M, NETWORK_GATE_SIGMA * sqrt(unanchored.accuracyM * unanchored.accuracyM + network.accuracyM * network.accuracyM)) +
                NETWORK_LAG_SPEED_MPS * ageS
        } else Double.POSITIVE_INFINITY
        if (
            integrity.state == IntegrityState.SPOOFING_SUSPECTED &&
            !unanchored.hasQuorum &&
            gnssAccepted &&
            network != null &&
            networkDistance != null &&
            networkDistance > networkGate
        ) {
            val fallback = when {
                anchorObs == null -> comparator.compare(listOf(network))
                anchorManager.isPriority -> comparator.compare(listOf(network), priority = anchorObs)
                else -> comparator.compare(listOf(network, anchorObs))
            }
            comparison = fallback.copy(
                rejected = (fallback.rejected + continuityResult.kept.filterNot { it in fallback.accepted } + continuityResult.dropped).distinct(),
            )
            integrity = IntegrityReport.merge(
                listOf(integrity, IntegrityReport(
                    IntegrityState.SPOOFING_SUSPECTED,
                    listOf("GNSS/WLS далеко от сети без независимого кворума; показана сеть с низким доверием"),
                )),
            )
        }
        // Позиция не пропадает молча: без других источников — положение по якорю с накопленной σ.
        // Якорь никогда не останавливает навигацию: если с ним все отсеяны, берём решение без якоря.
        val est = comparison.estimate ?: unanchored.estimate
        val estAcc = comparison.accuracyM ?: unanchored.accuracyM
        val usesAnchorFallback = est == null && anchor.anchor != null
        return PhenixSolution(
            point = if (usesAnchorFallback) anchor.propagatedPoint ?: anchor.anchor?.point else est,
            // Нижняя граница σ итога 2 м (R95 ≈ 5 м): «±3 м» в поле почти недостижимо (полевые испытания 08–12.11.2026),
            // а слияние нескольких источников с оптимистичной σ чипа давало σ < 1 м.
            accuracyM = ReportedAccuracy.apply(
                if (usesAnchorFallback) anchor.propagatedSigmaM ?: anchor.anchor?.accuracyM else estAcc,
                motionMode,
                raimAvailable = gnss?.raim?.status == RaimStatus.OK || gnss?.raim?.status == RaimStatus.EXCLUDED,
            ),
            integrity = integrity,
            anchor = anchor,
            comparison = comparison,
            gnss = gnss,
        )
    }

    private companion object {
        /** Состояния целостности, при которых доверенный якорь не идёт за оценкой. */
        val ALARM_STATES = setOf(
            IntegrityState.SPOOFING_SUSPECTED, IntegrityState.INCONSISTENT, IntegrityState.GNSS_LOST,
            IntegrityState.NAV_DATA_CORRUPTED, IntegrityState.NO_DATA,
        )

        /** Нижняя граница σ собственного решения: модель ошибок псевдодальностей оптимистична. */
        const val MIN_WLS_SIGMA_M = 3.0
        const val NETWORK_GATE_SIGMA = 4.0
        const val NETWORK_MIN_GATE_M = 1_000.0
        const val NETWORK_LAG_SPEED_MPS = 40.0
    }
}
