package ru.bkphenix.core.inertial

import ru.bkphenix.core.geo.GeoPoint
import ru.bkphenix.core.track.MotionMode

/** Отсчёт датчиков: время (нс, часы elapsedRealtime), ускорение м/с², угловая скорость рад/с, поле мкТл. */
public class ImuSample(
    public val timeNanos: Long,
    public val accel: DoubleArray,
    public val gyro: DoubleArray,
    public val mag: DoubleArray? = null,
)

/** Оценка счисления пути. */
public data class InertialEstimate(
    val point: GeoPoint,
    /** Горизонтальная погрешность 1σ, метры; растёт без ГНСС. */
    val sigmaM: Double,
    val speedMps: Double,
    val bearingDeg: Double?,
    /** Сколько прошло с последнего принятого решения ГНСС, мс. */
    val sinceFixMillis: Long,
    val stationary: Boolean,
    /** Сколько секунд с последнего фикса движение было не наблюдаемо (пешком: нет ни шагов, ни покоя). */
    val unobservedS: Double = 0.0,
)

/**
 * Счисление пути между решениями ГНСС: ориентация по Маджвику, ZUPT в покое, PDR (шаги по курсу
 * телефона) пешком, поворот скорости по гироскопу и запрет бокового скольжения в авто. Время всех
 * вызовов — одни часы (elapsedRealtime): ИИС в наносекундах, решения ГНСС и запросы — в миллисекундах.
 *
 * Пешком курс шага — курс верхнего края телефона: телефон держат перед собой. Если держат иначе
 * (в кармане), PDR даст неверное направление, но ГНСС после выхода из тени его исправит, а σ
 * честно растёт.
 */
public class InertialNavigator(mode: MotionMode = MotionMode.WALK) {
    public var mode: MotionMode = mode
        set(value) {
            field = value
            filter.accelNoise = accelNoise(value)
        }

    private val orientation = MadgwickFilter()
    private val zupt = ZuptDetector()
    private val steps = StepDetector()
    private var filter = NavigationFilter(accelNoise(mode))
    private var lastImuNanos: Long? = null
    private var lastStepNanos: Long? = null
    private var lastFixMillis: Long? = null
    private var lastConstraintNanos = 0L
    private var stationary = false
    private var distanceSinceFix = 0.0
    private val gyroBias = DoubleArray(3)
    private var headingOffsetDeg = 0.0
    private var headingOffsetSigmaDeg = INITIAL_HEADING_SIGMA_DEG
    private var alignAnchor: GeoPoint? = null
    private var stepSin = 0.0
    private var stepCos = 0.0
    private var stepCount = 0
    private var magSeen = false
    private var headingAligned = false
    private var stillSamples = 0
    private var unobservedS = 0.0
    private var stillS = 0.0
    private var lastGnssSpeedMps: Double? = null
    private var lastFixPoint: GeoPoint? = null
    private var lastFixForStep: GeoPoint? = null
    private var stepFactorSum = 0.0

    /** Шаги, покой и поворот для сверки с ГНСС — во всех режимах, без привязки к счислению. */
    public val sensing: MotionSensing = MotionSensing()

    /** Текущий коэффициент длины шага Вайнберга. */
    public val stepWeinbergK: Double get() = steps.stepLength.weinbergK

    /** Оценка смещения гироскопа, рад/с (обновляется в покое). */
    public val gyroBiasRadS: DoubleArray get() = gyroBias.copyOf()

    /** Откалиброван ли гироскоп: накоплено ≥ 2 с покоя. */
    public val gyroCalibrated: Boolean get() = stillSamples >= GYRO_CALIBRATED_SAMPLES

    /**
     * Магнитное склонение, градусы (восток положителен): истинный курс = магнитный + склонение.
     * Задаётся по позиции из модели WMM (на Android — GeomagneticField); 0 — курс остаётся магнитным.
     */
    public var declinationDeg: Double = 0.0

    /** Истинный курс оси y телефона, градусы от севера. */
    public val headingDeg: Double get() = normalizeDeg(orientation.headingDeg + declinationDeg)

    /** Курс по компасу (верх телефона) или null, если магнитометра ещё не было — тогда курс только по гироскопу. */
    public val compassHeadingDeg: Double? get() = if (magSeen) headingDeg else null

    public fun onImu(s: ImuSample) {
        val prev = lastImuNanos
        lastImuNanos = s.timeNanos
        if (prev == null || s.timeNanos <= prev) return
        val dt = (s.timeNanos - prev) / 1e9
        if (dt > MAX_IMU_GAP_S) return
        if (s.mag != null) magSeen = true
        stationary = zupt.update(s.accel, s.gyro)
        // Калибровка смещения гироскопа в покое (ZUPT): в покое истинная угловая скорость ≈ 0.
        if (stationary) {
            for (k in 0..2) gyroBias[k] += GYRO_BIAS_GAIN * (s.gyro[k] - gyroBias[k])
            stillSamples++
        }
        val gyro = DoubleArray(3) { s.gyro[it] - gyroBias[it] }
        orientation.update(gyro, s.accel, s.mag, dt)
        sensing.onSample(s.timeNanos, s.accel, gyro, orientation.verticalRate(gyro))
        if (!filter.isInitialized) return
        val ms = s.timeNanos / NANOS_PER_MILLI
        filter.predict(ms)
        distanceSinceFix += filter.speedMps * dt
        // Без фикса σ обязана расти и тогда, когда скорость фильтра нулевая: телефон может двигаться
        // незамеченным (шаги не распознаны, вагон МЦК, рука). Покой (ZUPT) — медленный рост, «ни шагов,
        // ни покоя» пешком — рост со скоростью неспешной ходьбы.
        val allowZupt = stationary && (
            !mode.wheeled || (lastGnssSpeedMps ?: filter.speedMps) < zuptMaxSpeed(mode)
        )
        if (allowZupt) {
            stillS += dt
        } else if (stationary) {
            // Датчики похожи на покой, но машина едет: не считаем это стоянкой.
        } else if (mode == MotionMode.WALK && lastStepNanos.let { it == null || s.timeNanos - it > NO_STEP_NANOS }) {
            unobservedS += dt
        }
        if (allowZupt) {
            // В машине ровный ход по шоссе похож на покой ИИБ: ZUPT только если последняя
            // скорость ГНСС мала или фильтр уже почти стоит. Иначе счисление показывает 0
            // при 70–110 км/ч (сеанс 0.8.2).
            filter.zeroVelocity()
            stationary = true
            return
        }
        if (stationary && !allowZupt) stationary = false
        when (mode) {
            MotionMode.WALK -> steps.update(s.timeNanos, s.accel)?.let { step ->
                val period = lastStepNanos?.let { (step.timeNanos - it) / 1e9 }?.coerceIn(MIN_STEP_S, MAX_STEP_S) ?: TYPICAL_STEP_S
                lastStepNanos = step.timeNanos
                val raw = Math.toRadians(headingDeg)
                stepSin += kotlin.math.sin(raw); stepCos += kotlin.math.cos(raw); stepCount++
                stepFactorSum += step.weinbergFactor
                filter.updateVelocity(step.lengthM / period, normalizeDeg(headingDeg + headingOffsetDeg), PDR_SPEED_SIGMA)
            }
            MotionMode.CAR, MotionMode.SCOOTER -> {
                filter.rotateVelocity(orientation.verticalRate(s.gyro) * dt)
                val minSpeed = if (mode == MotionMode.SCOOTER) MIN_SCOOTER_SPEED else MIN_CAR_SPEED
                if (filter.speedMps > minSpeed && s.timeNanos - lastConstraintNanos >= CONSTRAINT_PERIOD_NANOS) {
                    filter.lateralConstraint(filter.bearingDeg)
                    lastConstraintNanos = s.timeNanos
                }
            }
            MotionMode.NONE -> Unit
        }
    }

    /** Решение ГНСС (или итог компаратора) с СКО [sigmaM]; true — принято фильтром. */
    public fun onFix(point: GeoPoint, sigmaM: Double, timeMillis: Long): Boolean {
        val ok = filter.updatePosition(point, sigmaM, timeMillis)
        if (ok) alignHeading(point, sigmaM)
        if (ok) {
            val prev = lastFixPoint
            if (prev != null && lastFixMillis != null) {
                val dt = (timeMillis - lastFixMillis!!) / 1000.0
                if (dt > 0.2) lastGnssSpeedMps = prev.distanceTo(point) / dt
            }
            if (mode == MotionMode.WALK && lastFixForStep != null && stepFactorSum > 0.0 && sigmaM <= 15.0) {
                steps.stepLength.observeTrustedSegment(lastFixForStep!!.distanceTo(point), stepFactorSum)
                stepFactorSum = 0.0
            }
            lastFixPoint = point
            lastFixForStep = point
            lastFixMillis = timeMillis
            distanceSinceFix = 0.0
            unobservedS = 0.0
            stillS = 0.0
        }
        return ok
    }

    /**
     * Выравнивание курса шагов по курсу ГНСС: телефон держат как угодно (в руке, в кармане), магнитометр
     * у домов искажён, без него курс по гироскопу произволен. Смещение «курс телефона → курс движения»
     * оценивается по участкам между решениями длиной ≥ [ALIGN_MIN_DISTANCE_M]; его σ входит в погрешность.
     */
    private fun alignHeading(point: GeoPoint, sigmaM: Double) {
        val anchor = alignAnchor
        // Без магнитометра курс телефона произволен: смещение неизвестно в пределах ±180°.
        if (!magSeen && !headingAligned) headingOffsetSigmaDeg = NO_MAG_HEADING_SIGMA_DEG
        if (anchor == null || stepCount == 0) {
            alignAnchor = point; stepSin = 0.0; stepCos = 0.0; stepCount = 0
            return
        }
        val d = anchor.distanceTo(point)
        if (d < ALIGN_MIN_DISTANCE_M.coerceAtLeast(4 * sigmaM)) return
        if (stepCount >= ALIGN_MIN_STEPS) {
            val course = anchor.bearingTo(point)
            val phone = Math.toDegrees(kotlin.math.atan2(stepSin, stepCos))
            val innovation = wrap180(course - phone - headingOffsetDeg)
            val courseSigma = Math.toDegrees(kotlin.math.atan2(kotlin.math.sqrt(2.0) * sigmaM, d))
            val k = headingOffsetSigmaDeg * headingOffsetSigmaDeg /
                (headingOffsetSigmaDeg * headingOffsetSigmaDeg + courseSigma * courseSigma)
            headingOffsetDeg = wrap180(headingOffsetDeg + k * innovation)
            headingAligned = true
            headingOffsetSigmaDeg = kotlin.math.sqrt((1 - k) * headingOffsetSigmaDeg * headingOffsetSigmaDeg)
                .coerceAtLeast(MIN_HEADING_SIGMA_DEG)
        }
        alignAnchor = point; stepSin = 0.0; stepCos = 0.0; stepCount = 0
    }

    /** Смещение курса движения относительно курса телефона, градусы, и его σ. */
    public val headingOffset: Pair<Double, Double> get() = headingOffsetDeg to headingOffsetSigmaDeg

    /** Оценка на момент [nowMillis] или null, если не было решений или погрешность выросла выше предела режима. */
    public fun estimate(nowMillis: Long): InertialEstimate? {
        if (!filter.isInitialized || mode == MotionMode.NONE) return null
        filter.predict(nowMillis)
        // Ошибки PDR и гироскопа коррелированы (смещение курса, масштаб шага): фильтр, считающий
        // отсчёты независимыми, их недооценивает, поэтому добавляем дрейф, пропорциональный пути.
        // Плюс ошибка курса: σ смещения курса и дрейф гироскопа без магнитометра.
        val headingSigma = if (mode.pedestrian) Math.toRadians(headingOffsetSigmaDeg) else 0.0
        val drift = kotlin.math.hypot(DRIFT_PER_METER * distanceSinceFix, distanceSinceFix * kotlin.math.sin(headingSigma.coerceAtMost(Math.PI / 2)))
        val unobserved = UNOBSERVED_SPEED_MPS * unobservedS + STILL_DRIFT_MPS * stillS
        // Динамика: прогноз отстаёт от разгона и торможения, а метка времени фикса гуляет на ±0,5 с. Без этого
        // счисление с σ 2 м «опровергало» верную ГНСС в 11–15 м на каждом разгоне в машине, и трек
        // становился пунктирным (поездки 15.11.2026: 90 % эпох «ГНСС не согласуется» с счислением).
        val sinceFixS = ((nowMillis - (lastFixMillis ?: nowMillis)) / 1000.0).coerceIn(0.0, DYNAMICS_HORIZON_S)
        val accelSigma = when (mode) {
            MotionMode.CAR -> CAR_ACCEL_SIGMA_MPS2
            MotionMode.SCOOTER -> SCOOTER_ACCEL_SIGMA_MPS2
            else -> WALK_ACCEL_SIGMA_MPS2
        }
        val dynamics = kotlin.math.hypot(filter.speedMps * FIX_TIMING_SIGMA_S, 0.5 * accelSigma * sinceFixS * sinceFixS)
        val sigma = kotlin.math.sqrt(filter.sigmaM * filter.sigmaM + drift * drift + unobserved * unobserved + dynamics * dynamics)
            .coerceAtLeast(minSigma(mode))
        if (sigma > maxSigma(mode)) return null
        val point = filter.point ?: return null
        val moving = filter.speedMps > MIN_MOVING_MPS
        return InertialEstimate(
            point, sigma, filter.speedMps, if (moving) filter.bearingDeg else null,
            nowMillis - (lastFixMillis ?: nowMillis), stationary, unobservedS,
        )
    }

    public fun reset() {
        orientation.reset(); zupt.reset(); steps.reset()
        lastImuNanos = null; lastStepNanos = null; lastFixMillis = null; distanceSinceFix = 0.0
        gyroBias.fill(0.0); stillSamples = 0
        headingOffsetDeg = 0.0; headingOffsetSigmaDeg = INITIAL_HEADING_SIGMA_DEG
        alignAnchor = null; stepSin = 0.0; stepCos = 0.0; stepCount = 0
        magSeen = false; headingAligned = false
        unobservedS = 0.0; stillS = 0.0
        lastGnssSpeedMps = null; lastFixPoint = null; lastFixForStep = null; stepFactorSum = 0.0
        steps.stepLength.resetCalibrationKeepK()
        filter = NavigationFilter(accelNoise(mode))
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val GYRO_BIAS_GAIN = 0.01
        const val INITIAL_HEADING_SIGMA_DEG = 30.0
        const val MIN_HEADING_SIGMA_DEG = 3.0
        const val NO_MAG_HEADING_SIGMA_DEG = 90.0
        const val ALIGN_MIN_DISTANCE_M = 15.0
        const val ALIGN_MIN_STEPS = 4
        const val GYRO_CALIBRATED_SAMPLES = 200
        const val MAX_IMU_GAP_S = 0.5
        const val MIN_STEP_S = 0.3
        const val MAX_STEP_S = 1.5
        const val TYPICAL_STEP_S = 0.55
        const val PDR_SPEED_SIGMA = 0.3
        const val MIN_CAR_SPEED = 2.0
        const val MIN_SCOOTER_SPEED = 1.2
        const val MIN_MOVING_MPS = 0.5
        const val CONSTRAINT_PERIOD_NANOS = 100_000_000L

        /** Пешком без шагов дольше этого движение считается ненаблюдаемым. */
        const val NO_STEP_NANOS = 2_000_000_000L
        /** Рост σ при ненаблюдаемом движении пешком, м/с (неспешная ходьба). */
        const val UNOBSERVED_SPEED_MPS = 0.7
        /** Рост σ в покое (ZUPT), м/с: покой определяется с ошибками, телефон могут переложить. */
        const val STILL_DRIFT_MPS = 0.02
        /** Неопределённость метки времени фикса, с. */
        const val FIX_TIMING_SIGMA_S = 0.5
        /** Неучтённое ускорение (1σ), м/с²: в машине разгон и торможение, пешком — смена темпа. */
        const val CAR_ACCEL_SIGMA_MPS2 = 3.0
        const val SCOOTER_ACCEL_SIGMA_MPS2 = 2.0
        const val WALK_ACCEL_SIGMA_MPS2 = 1.0
        /** Горизонт вклада ускорения; дальше рост σ задаёт модель дрейфа. */
        const val DYNAMICS_HORIZON_S = 3.0

        /** Нижний предел σ счисления, м — согласован с [ru.bkphenix.core.geo.ReportedAccuracy]. */
        const val MIN_SIGMA_M = 5.0
        const val MIN_CAR_SIGMA_M = 9.0
        const val MIN_SCOOTER_SIGMA_M = 6.0
        const val CAR_ZUPT_MAX_SPEED_MPS = 2.5
        const val SCOOTER_ZUPT_MAX_SPEED_MPS = 1.8

        /** Дрейф счисления: 8 % пройденного без ГНСС пути (1σ). */
        const val DRIFT_PER_METER = 0.08

        fun accelNoise(mode: MotionMode): Double = when (mode) {
            MotionMode.WALK -> 0.5
            MotionMode.SCOOTER -> 1.2
            MotionMode.CAR -> 2.0
            MotionMode.NONE -> 1.0
        }

        fun maxSigma(mode: MotionMode): Double = when (mode) {
            MotionMode.WALK -> 50.0
            MotionMode.SCOOTER -> 80.0
            MotionMode.CAR -> 150.0
            MotionMode.NONE -> 0.0
        }

        fun minSigma(mode: MotionMode): Double = when (mode) {
            MotionMode.CAR -> MIN_CAR_SIGMA_M
            MotionMode.SCOOTER -> MIN_SCOOTER_SIGMA_M
            else -> MIN_SIGMA_M
        }

        fun zuptMaxSpeed(mode: MotionMode): Double =
            if (mode == MotionMode.SCOOTER) SCOOTER_ZUPT_MAX_SPEED_MPS else CAR_ZUPT_MAX_SPEED_MPS
    }
}

private fun wrap180(d: Double): Double = ((d + 540.0) % 360.0) - 180.0

private fun normalizeDeg(d: Double): Double = ((d % 360.0) + 360.0) % 360.0
