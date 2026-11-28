package com.frederic22.hyperextreme.hook.infinity

import android.content.res.AssetManager
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Infinity 3 类主题数据解析与校验（S8 经典星云 / N8 七巧板 / Infinity 1.0 几何多面体）。
 */
internal object InfinityThemeCatalog {
    val SLUGS = arrayOf(
        "black", "gold", "blue", "orchid", "pink", "silver",
        "n8-black", "n8-blue", "n8-gold", "n8-orchid",
        "polygon-black-1", "polygon-black-2", "polygon-blue-1", "polygon-blue-2",
        "polygon-gold-1", "polygon-gold-2", "polygon-orchid-1", "polygon-orchid-2",
        "polygon-purple-1", "polygon-purple-2",
    )
    val LAYERS = intArrayOf(16, 16, 8, 9, 10, 10, 11, 9, 9, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    private val POLYGON_COLORS = arrayOf("black", "blue", "gold", "orchid", "purple")

    fun supports(variant: Int): Boolean = variant >= 801 && variant < 801 + SLUGS.size

    fun polygonColor(variant: Int): String = POLYGON_COLORS[(variant - 811) / 2]
}

internal class InfinityS8Theme(assets: AssetManager, variant: Int) {
    val index: Int = variant - 801
    val directory: String = "infinity/${InfinityThemeCatalog.SLUGS[index]}/"
    val homePositions: FloatArray
    val aodPositions: FloatArray
    val homeColors: Array<FloatArray>
    val aodColors: Array<FloatArray>
    val vertices: Array<FloatArray>

    init {
        if (variant !in 801..806) throw IOException("Not an S8 Infinity theme: $variant")
        try {
            val source = JSONObject(InfinityAssetGl.text(assets, "${directory}theme.json"))
            if (source.getInt("source_theme_index") != index) throw JSONException("Theme index mismatch")
            homePositions = vector(source.getJSONArray("home_positions"))
            homeColors = matrix(source.getJSONArray("home_colors_rgb255"), 3)
            aodPositions = vector(source.getJSONArray("aod_positions").getJSONArray(0))
            aodColors = matrix(source.getJSONArray("aod_colors_rgb255").getJSONArray(0), 3)
            vertices = matrix(source.getJSONArray("effect_vertices_normalized"), 24)
            if (vertices.size != InfinityThemeCatalog.LAYERS[index]) throw JSONException("Effect layer count")
            validateGradient(homePositions, homeColors)
            validateGradient(aodPositions, aodColors)
        } catch (e: JSONException) {
            throw IOException("Invalid S8 Infinity data", e)
        }
    }
}

internal class InfinityExpansionTheme(assets: AssetManager, val variant: Int) {
    val polygon: Boolean = variant >= 811
    val directory: String = "infinity/${InfinityThemeCatalog.SLUGS[variant - 801]}/"
    val atlas: String
    val background: FloatArray
    val homePositions: FloatArray
    val aodPositions: FloatArray
    val homeColors: Array<FloatArray>
    val aodColors: Array<FloatArray>
    val points: FloatArray
    val faces: FloatArray
    val lines: FloatArray
    val layers: Array<Layer>
    val tiltGain: Float
    val lockMode: Int
    val homeMode: Int

    class Layer(source: JSONObject) {
        val opacity: Float = source.getDouble("opacity").toFloat().also {
            if (!it.isFinite() || it < 0f || it > 1f) throw JSONException("Opacity")
        }
        val position: FloatArray = vector(source.getJSONArray("position"), 2)
        val entrance: FloatArray = vector(source.getJSONArray("entrance"), 2)
        val exit: FloatArray = vector(source.getJSONArray("exit"), 2)
        val components: Array<Component>

        init {
            val data = source.getJSONArray("components")
            if (data.length() !in 1..4) throw JSONException("Component count")
            components = Array(data.length()) { Component(data.getJSONObject(it)) }
        }
    }

    class Component(data: JSONObject) {
        val role: Int = data.getInt("role")
        val masked: Boolean = data.getBoolean("masked")
        val vertices: FloatArray = vector(data.getJSONArray("vertices"), 36)
        val maskMove: FloatArray = vector(data.getJSONArray("mask_move"), 2)

        init {
            if (role !in 0..3) throw JSONException("Component role")
            for (i in vertices.indices) {
                if (i % 6 >= 2 && (vertices[i] < 0f || vertices[i] > 1f)) throw JSONException("Atlas UV")
            }
        }
    }

    init {
        if (variant < 807 || !InfinityThemeCatalog.supports(variant)) {
            throw IOException("Unknown Infinity expansion: $variant")
        }
        try {
            val json = JSONObject(InfinityAssetGl.text(assets, "${directory}theme.json"))
            if (json.getInt("variant") != variant) throw JSONException("Infinity identity mismatch")
            if (json.getString("kind") != if (polygon) "polygon" else "n8") {
                throw JSONException("Infinity renderer mismatch")
            }
            if (polygon) {
                val path = json.getString("directory")
                if (path != "infinity/polygon/${InfinityThemeCatalog.polygonColor(variant)}/") {
                    throw JSONException("Mesh path")
                }
                atlas = path
                points = binary(assets, "${path}points.bin")
                faces = binary(assets, "${path}faces.bin")
                lines = binary(assets, "${path}lines.bin")
                if (points.size != json.getInt("vertex_count") * 10 ||
                    faces.size != json.getInt("face_count") * 30 ||
                    lines.size % 20 != 0
                ) {
                    throw JSONException("Mesh count")
                }
                lockMode = json.getInt("lock_mode")
                homeMode = json.getInt("home_mode")
                if (lockMode != 1 + (variant - 811) % 2 || homeMode != lockMode + 1) {
                    throw JSONException("Scene profile")
                }
                layers = emptyArray()
                tiltGain = 0f
                background = FloatArray(0)
                homePositions = FloatArray(0)
                aodPositions = FloatArray(0)
                homeColors = emptyArray()
                aodColors = emptyArray()
            } else {
                atlas = json.getString("atlas")
                if (atlas != "${directory}atlas.webp") throw JSONException("Atlas path")
                background = vector(json.getJSONArray("background"), 36)
                homePositions = vector(json.getJSONArray("home_positions"))
                homeColors = matrix(json.getJSONArray("home_colors"), 3)
                aodPositions = vector(json.getJSONArray("aod_positions"))
                aodColors = matrix(json.getJSONArray("aod_colors"), 3)
                validateGradient(homePositions, homeColors)
                validateGradient(aodPositions, aodColors)
                val source = json.getJSONArray("layers")
                layers = Array(source.length()) { Layer(source.getJSONObject(it)) }
                if (layers.size != InfinityThemeCatalog.LAYERS[variant - 801]) {
                    throw JSONException("Tangram count")
                }
                tiltGain = json.getDouble("tilt_gain").toFloat()
                if (!tiltGain.isFinite() || tiltGain < 0f || tiltGain > 1f) throw JSONException("Tilt gain")
                lockMode = 0
                homeMode = 0
                points = FloatArray(0)
                faces = FloatArray(0)
                lines = FloatArray(0)
            }
        } catch (e: JSONException) {
            throw IOException("Invalid Infinity expansion data", e)
        }
    }

    private fun binary(assets: AssetManager, path: String): FloatArray {
        val data = InfinityAssetGl.bytes(assets, path)
        if (data.isEmpty() || data.size % 40 != 0 || data.size > 2_000_000) {
            throw IOException("Invalid mesh length: $path")
        }
        val result = FloatArray(data.size / 4)
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result)
        for (f in result) if (!f.isFinite()) throw IOException("Non-finite mesh coordinate")
        return result
    }
}

private fun validateGradient(positions: FloatArray, colors: Array<FloatArray>) {
    if (positions.size != colors.size || positions.size < 2 ||
        positions[0] != 0f || positions[positions.lastIndex] != 2960f
    ) {
        throw JSONException("Gradient extent")
    }
    for (i in 1 until positions.size) {
        if (positions[i] <= positions[i - 1]) throw JSONException("Gradient order")
    }
}

private fun vector(array: JSONArray, expected: Int = -1): FloatArray {
    if (expected >= 0 && array.length() != expected) throw JSONException("Vector length")
    return FloatArray(array.length()) { i ->
        array.getDouble(i).toFloat().also { if (!it.isFinite()) throw JSONException("Non-finite value") }
    }
}

private fun matrix(array: JSONArray, cols: Int): Array<FloatArray> =
    Array(array.length()) { vector(array.getJSONArray(it), cols) }
