package ru.bkphenix.core.integrity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.bkphenix.core.PhenixCore
import ru.bkphenix.core.geo.ErrorCircle
import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.geo.ReportedAccuracy
import ru.bkphenix.core.gnss.DeviceGnssProfile
import ru.bkphenix.core.gnss.DeviceGnssProfileSelector
import ru.bkphenix.core.inertial.ImuSample
import ru.bkphenix.core.inertial.InertialNavigator
import ru.bkphenix.core.inertial.StepLengthModel
import ru.bkphenix.core.model.PositionObservation
import ru.bkphenix.core.model.PositionSource
import ru.bkphenix.core.radio.CellOutlierFilter
import ru.bkphenix.core.radio.LearnedCellDatabase
import ru.bkphenix.core.track.MotionMode
import kotlin.math.sin

class CoreBehaviorTest {
    private val home = GeoPoint(55.7512, 37.6184)

    @Test
    fun `нижняя граница σ — 5 м пешком и 9 м в машине без RAIM`() {
        assertEquals(5.0, ReportedAccuracy.floorSigmaM(MotionMode.WALK, raimAvailable = false))
        assertEquals(6.0, ReportedAccuracy.floorSigmaM(MotionMode.SCOOTER, raimAvailable = false))
        assertEquals(9.0, ReportedAccuracy.floorSigmaM(MotionMode.CAR, raimAvailable = false))
        assertEquals(5.0, ReportedAccuracy.floorSigmaM(MotionMode.CAR, raimAvailable = true))
        val core = PhenixCore().apply { motionMode = MotionMode.WALK }
        val walk = core.solve(listOf(PositionObservation(PositionSource.GNSS, home, 1.5, 0)), 0)
        assertTrue(walk.accuracyM!! >= 5.0, "пешком σ ${walk.accuracyM}")
        assertTrue(ErrorCircle.radius(walk.accuracyM!!) >= 12.0)
        val carCore = PhenixCore().apply { motionMode = MotionMode.CAR }
        val car = carCore.solve(listOf(PositionObservation(PositionSource.GNSS, home, 1.5, 0)), 0)
        assertTrue(car.accuracyM!! >= 9.0, "машина без RAIM σ ${car.accuracyM}")
    }

    @Test
    fun `честная точка остаётся внутри заявленного круга 95 процентов`() {
        val core = PhenixCore().apply { motionMode = MotionMode.WALK }
        var inside = 0
        var total = 0
        repeat(40) { t ->
            val truth = home.offset(1.2 * t, 20.0)
            val noisy = truth.offset(2.0, 80.0)
            val s = core.solve(listOf(PositionObservation(PositionSource.GNSS, noisy, 3.0, t * 1000L)), t * 1000L)
            val r95 = ErrorCircle.radius(s.accuracyM ?: return@repeat)
            total++
            if (s.point != null && s.point!!.distanceTo(truth) <= r95) inside++
        }
        assertTrue(total >= 30)
        assertTrue(inside.toDouble() / total >= 0.95, "внутри круга $inside из $total")
    }

    @Test
    fun `гистерезис допуска не мигает на границе согласия`() {
        val c = ru.bkphenix.core.compare.PositionComparator()
        val gnss = PositionObservation(PositionSource.GNSS, home, 5.0, 0)
        val near = PositionObservation(PositionSource.CELL, home.offset(20.0, 0.0), 5.0, 0)
        val first = c.compare(listOf(gnss, near))
        assertTrue(first.accepted.size == 2)
        val border = PositionObservation(PositionSource.CELL, home.offset(24.0, 0.0), 5.0, 1000)
        val held = c.compare(listOf(gnss, border))
        assertTrue(held.accepted.any { it.source == PositionSource.CELL }, "принятая сота удерживается гистерезисом")
    }

    @Test
    fun `удержание целостности не отпускает подозрение с первой спокойной эпохи`() {
        val hold = IntegrityHold(clearEpochs = 3)
        assertEquals(IntegrityState.SUSPICIOUS, hold.filter(IntegrityReport(IntegrityState.SUSPICIOUS, listOf("нет кворума"))).state)
        assertEquals(IntegrityState.SUSPICIOUS, hold.filter(IntegrityReport.OK).state)
        assertEquals(IntegrityState.SUSPICIOUS, hold.filter(IntegrityReport.OK).state)
        assertEquals(IntegrityState.OK, hold.filter(IntegrityReport.OK).state)
        assertEquals(
            IntegrityState.SPOOFING_SUSPECTED,
            hold.filter(IntegrityReport(IntegrityState.SPOOFING_SUSPECTED, listOf("скачок"))).state,
        )
    }

    @Test
    fun `непрерывная ГНСС отбрасывает соту в 18 км без подозрения на подмену`() {
        val core = PhenixCore()
        var last = core.solve(listOf(PositionObservation(PositionSource.GNSS, home, 4.0, 0)), 0)
        repeat(8) { t ->
            val p = home.offset(12.0 * (t + 1), 90.0)
            last = core.solve(
                listOf(
                    PositionObservation(PositionSource.GNSS, p, 4.0, (t + 1) * 1000L),
                    PositionObservation(PositionSource.CELL, p.offset(17_800.0, 0.0), 800.0, (t + 1) * 1000L),
                ),
                (t + 1) * 1000L,
            )
        }
        assertTrue(last.integrity.state != IntegrityState.SPOOFING_SUSPECTED, "состояние ${last.integrity.state} ${last.integrity.reasons}")
        assertTrue(last.point!!.distanceTo(home.offset(12.0 * 8, 90.0)) < 30.0)
        val jump1 = last.point!!
        val next = core.solve(
            listOf(
                PositionObservation(PositionSource.GNSS, home.offset(12.0 * 9, 90.0), 4.0, 9_000),
                PositionObservation(PositionSource.CELL, home.offset(17_800.0, 0.0), 800.0, 9_000),
            ),
            9_000,
        )
        assertTrue(jump1.distanceTo(next.point!!) < 40.0, "скачок итога ${jump1.distanceTo(next.point!!)}")
    }

    @Test
    fun `фильтр выбросов сот не трогает холодный старт`() {
        val gnss = PositionObservation(PositionSource.GNSS, home.offset(17_800.0, 0.0), 5.0, 0)
        val cell = PositionObservation(PositionSource.CELL, home, 500.0, 0)
        val (kept, dropped) = CellOutlierFilter.rejectOutliers(listOf(gnss, cell), gnssContinuous = false)
        assertTrue(dropped.isEmpty())
        assertEquals(2, kept.size)
        val spoofCore = PhenixCore()
        val cold = spoofCore.solve(listOf(gnss, cell), 0)
        assertEquals(IntegrityState.SPOOFING_SUSPECTED, cold.integrity.state)
    }

    @Test
    fun `в машине ZUPT не обнуляет скорость на ровном шоссе`() {
        val nav = InertialNavigator(MotionMode.CAR)
        var tNanos = 0L
        val dt = 10_000_000L
        for (s in 0 until 15) {
            for (k in 0 until 100) {
                tNanos += dt
                nav.onImu(ImuSample(tNanos, doubleArrayOf(0.02 * sin(s + k / 100.0), 0.0, 9.81), doubleArrayOf(0.0, 0.0, 0.0)))
            }
            nav.onFix(home.offset(25.0 * s, 90.0), 4.0, tNanos / 1_000_000)
        }
        repeat(80) {
            tNanos += dt
            nav.onImu(ImuSample(tNanos, doubleArrayOf(0.01, 0.0, 9.81), doubleArrayOf(0.0, 0.0, 0.0)))
        }
        val e = nav.estimate(tNanos / 1_000_000)!!
        assertTrue(e.speedMps > 10.0, "скорость счисления ${e.speedMps} м/с при ходе ~25 м/с")
        assertFalse(e.stationary)
    }

    @Test
    fun `калибровка длины шага сдвигает коэффициент к доверенному пути`() {
        val model = StepLengthModel()
        val before = model.weinbergK
        model.observeTrustedSegment(40.0, 40.0 / 0.60)
        assertTrue(model.weinbergK > before, "K ${model.weinbergK} после калибровки")
        assertTrue(model.lengthM(4.0) in 0.3..1.2)
    }

    @Test
    fun `просроченная выученная сота не отвечает и уступает офлайн-базе`() {
        val fallback = LearnedCellDatabase()
        val db = LearnedCellDatabase(fallback)
        val cell = ru.bkphenix.core.radio.CellMeasurement(
            ru.bkphenix.core.radio.CellTechnology.LTE, 250, 2, 100, 55, null, -80, null, true,
        )
        val t0 = 1_790_000_000_000L
        for (i in 0 until 3) db.learn(listOf(cell), home.offset(i * 80.0, 0.0), 10.0, t0 + i * 60_000L)
        assertTrue(db.find(cell, t0 + 180_000L) != null)
        val staleAt = t0 + LearnedCellDatabase.MAX_AGE_MS + 180_000L
        assertEquals(null, db.find(cell, staleAt))
    }

    @Test
    fun `профиль переключается когда фиксы пропали а спутники живы`() {
        val sel = DeviceGnssProfileSelector()
        val now = 100_000L
        val p = sel.observe(now, lastFixElapsedMs = 70_000L, lastStatusElapsedMs = 99_000L, lastMeasurementsElapsedMs = 99_000L)
        assertEquals(DeviceGnssProfile.FIXES_LOST_WITH_SATELLITES.id, p.id)
        val back = sel.observe(now + 1_000, lastFixElapsedMs = now, lastStatusElapsedMs = now, lastMeasurementsElapsedMs = now)
        assertEquals(DeviceGnssProfile.DEFAULT.id, back.id)
    }
}
