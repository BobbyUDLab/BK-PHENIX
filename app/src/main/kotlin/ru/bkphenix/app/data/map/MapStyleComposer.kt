package ru.bkphenix.app.data.map

import org.json.JSONArray
import org.json.JSONObject
import ru.bkphenix.core.map.EuropeanRussia

/** Собирает стиль: обзор до z12 и подробный регион с z12, без сторонних тайлов. */
object MapStyleComposer {
    fun compose(baseJson: String, overviewUrl: String?, detailUrl: String?): String {
        val root = JSONObject(baseJson)
        val sources = root.getJSONObject("sources")
        val proto = sources.getJSONObject("protomaps")
        when {
            overviewUrl != null && detailUrl != null -> {
                proto.put("url", "pmtiles://$overviewUrl")
                proto.put("maxzoom", EuropeanRussia.OVERVIEW_MAX_ZOOM)
                val detail = JSONObject(proto.toString())
                detail.put("url", "pmtiles://$detailUrl")
                detail.remove("maxzoom")
                detail.put("minzoom", EuropeanRussia.DETAIL_MIN_ZOOM)
                sources.put("protomaps-detail", detail)
                val layers = root.getJSONArray("layers")
                val extra = JSONArray()
                for (i in 0 until layers.length()) {
                    val layer = layers.getJSONObject(i)
                    if (layer.optString("source") == "protomaps") {
                        if (!layer.has("maxzoom") || layer.getDouble("maxzoom") > EuropeanRussia.OVERVIEW_MAX_ZOOM) {
                            layer.put("maxzoom", EuropeanRussia.OVERVIEW_MAX_ZOOM.toDouble())
                        }
                        val copy = JSONObject(layer.toString())
                        copy.put("id", layer.getString("id") + "-detail")
                        copy.put("source", "protomaps-detail")
                        copy.put("minzoom", maxOf(layer.optDouble("minzoom", 0.0), EuropeanRussia.DETAIL_MIN_ZOOM.toDouble()))
                        copy.remove("maxzoom")
                        extra.put(copy)
                    }
                }
                for (i in 0 until extra.length()) layers.put(extra.getJSONObject(i))
            }
            detailUrl != null -> proto.put("url", "pmtiles://$detailUrl")
            overviewUrl != null -> proto.put("url", "pmtiles://$overviewUrl")
            else -> proto.put("url", "pmtiles://file:///missing.pmtiles")
        }
        return root.toString()
    }
}
