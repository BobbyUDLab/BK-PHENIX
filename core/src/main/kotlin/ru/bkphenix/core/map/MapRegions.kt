package ru.bkphenix.core.map

import ru.bkphenix.core.geo.GeoPoint

/** Прямоугольник WGS-84: юг, запад, север, восток. */
public data class MapBbox(
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
) {
    init {
        require(south < north && west < east) { "пустая рамка" }
    }

    public fun contains(lat: Double, lon: Double): Boolean =
        lat in south..north && lon in west..east

    public fun contains(p: GeoPoint): Boolean = contains(p.latitude, p.longitude)

    public val areaDeg2: Double get() = (north - south) * (east - west)

    /** Рамка в порядке pmtiles extract: запад, юг, восток, север. */
    public fun pmtilesBbox(): String = "$west,$south,$east,$north"

    /** Рамка сборщиков дорог и рельефа: юг, запад, север, восток. */
    public fun toolBbox(): String = "$south,$west,$north,$east"
}

/** Именованный регион подробной карты, дорог и рельефа. */
public data class MapRegion(
    val id: String,
    val title: String,
    val bbox: MapBbox,
)

/**
 * Покрытие: европейская Россия до Урала, включая Калининград.
 * Обзорный слой — вся рамка до z12; подробности, дороги и рельеф — по регионам,
 * потому что целиком территория не помещается в память телефона.
 */
public object EuropeanRussia {
    public val overviewBbox: MapBbox = MapBbox(41.15, 19.60, 70.00, 61.50)
    public const val OVERVIEW_MAX_ZOOM: Int = 12
    public const val DETAIL_MIN_ZOOM: Int = 12
    public const val DETAIL_MAX_ZOOM: Int = 15
    public const val LEGACY_REGION_ID: String = "moscow"

    public val regions: List<MapRegion> = listOf(
        MapRegion("kaliningrad", "Калининградская область", MapBbox(54.28, 19.60, 55.35, 22.95)),
        MapRegion("northwest", "Северо-Запад: Петербург, Псков, Новгород", MapBbox(57.80, 27.20, 61.40, 35.80)),
        MapRegion("kola", "Кольский полуостров и Карелия", MapBbox(61.20, 28.00, 70.00, 42.20)),
        MapRegion("arkhangelsk", "Архангельская область и север", MapBbox(61.20, 42.00, 68.20, 52.20)),
        MapRegion("center-west", "Центр: запад", MapBbox(52.40, 30.40, 57.20, 35.20)),
        MapRegion("moscow", "Москва и ближнее Подмосковье", MapBbox(54.20, 35.10, 57.00, 40.30)),
        MapRegion("center-east", "Центр: восток", MapBbox(53.40, 40.20, 58.60, 45.20)),
        MapRegion("center-south", "Центр: юг и Черноземье", MapBbox(50.40, 34.00, 54.30, 42.60)),
        MapRegion("volga-north", "Поволжье: север", MapBbox(55.40, 45.00, 61.40, 52.60)),
        MapRegion("volga-south", "Поволжье: юг", MapBbox(50.40, 42.40, 55.50, 52.60)),
        MapRegion("crimea", "Крым", MapBbox(44.30, 32.40, 46.30, 36.70)),
        MapRegion("south", "Юг: Ростов, Краснодар, Ставрополье", MapBbox(43.40, 36.50, 50.50, 44.60)),
        MapRegion("caucasus", "Северный Кавказ", MapBbox(41.15, 39.80, 45.20, 48.80)),
        MapRegion("ural-north", "Урал: север", MapBbox(56.40, 52.40, 62.00, 61.50)),
        MapRegion("ural-south", "Урал: юг", MapBbox(50.40, 52.40, 56.50, 61.50)),
    )

    private val byId: Map<String, MapRegion> = regions.associateBy { it.id }

    public fun region(id: String): MapRegion? = byId[id]

    public fun inCoverage(lat: Double, lon: Double): Boolean = overviewBbox.contains(lat, lon)

    /**
     * Регион текущей точки: среди содержащих рамку выбирается наименьший,
     * чтобы Москва не перекрывалась соседним «Центром».
     */
    public fun regionAt(lat: Double, lon: Double): MapRegion? =
        regions.filter { it.bbox.contains(lat, lon) }.minByOrNull { it.bbox.areaDeg2 }

    public fun regionAt(p: GeoPoint): MapRegion? = regionAt(p.latitude, p.longitude)
}
