package com.solidcraft.xr.data

import java.io.File
import kotlin.math.max

data class BridgeServer(
    val name: String,
    val host: String,
    val port: Int = 8765,
    val source: String = "mdns", // "mdns", "manual", "saved"
) {
    val baseUrl: String get() = "http://$host:$port"
    val wsUrl: String get() = "ws://$host:$port/ws"
    val key: String get() = "$host:$port"
}

data class BboxMm(
    val min: List<Float>,
    val max: List<Float>,
    val size: List<Float>,
    val center: List<Float>,
) {
    val maxExtentMeters: Float
        get() {
            val sx = size.getOrElse(0) { 100f }
            val sy = size.getOrElse(1) { 100f }
            val sz = size.getOrElse(2) { 100f }
            return max(sx, max(sy, sz)).coerceAtLeast(1f) / 1000f
        }

    val meanExtentMeters: Float
        get() {
            val sx = size.getOrElse(0) { 100f }
            val sy = size.getOrElse(1) { 100f }
            val sz = size.getOrElse(2) { 100f }
            return ((sx + sy + sz) / 3f).coerceAtLeast(1f) / 1000f
        }

    /**
     * SolidCraft CAD coordinates are Z-up in mm; SolidCraft GLB export is Y-up in metres
     * (glTF X = CAD X, glTF Y = CAD Z, glTF Z = -CAD Y).
     */
    fun gltfCenterMeters(): Triple<Float, Float, Float> {
        val cx = center.getOrElse(0) { 0f } / 1000f
        val cy = center.getOrElse(1) { 0f } / 1000f
        val cz = center.getOrElse(2) { 0f } / 1000f
        return Triple(cx, cz, -cy)
    }

    /**
     * Distance in metres from the glTF center (Y) down to the lowest vertex (min Y = CAD min Z).
     * Used to plant the model flush on a floor plane without clipping through it.
     */
    fun gltfBottomOffsetMeters(): Float {
        val cz = center.getOrElse(2) { 0f }
        val minZ = min.getOrElse(2) { cz - size.getOrElse(2) { 100f } * 0.5f }
        return ((cz - minZ).coerceAtLeast(0f)) / 1000f
    }

    fun formatDimensions(): String {
        val sx = size.getOrElse(0) { 0f }
        val sy = size.getOrElse(1) { 0f }
        val sz = size.getOrElse(2) { 0f }
        return "%.0f × %.0f × %.0f mm".format(sx, sy, sz)
    }
}

data class SolidCraftProject(
    val id: String,
    val name: String,
    val displayPath: String,
    val folder: String,
    val modifiedMs: Long,
    val sizeBytes: Long,
    val source: String, // "recent", "scan", "offline"
    val hasThumbnail: Boolean,
    val cachedBodyCount: Int? = null,
    val cachedBboxMm: BboxMm? = null,
    val isAvailableOffline: Boolean = false,
)

data class ExportMeta(
    val id: String,
    val name: String,
    val displayPath: String,
    val version: String,
    val quality: String,
    val glbUrl: String,
    val glbSizeBytes: Long,
    val bodyCount: Int,
    val bodyNames: List<String>,
    val bboxMm: BboxMm?,
    val totalMassG: Float?,
    val exportMs: Int,
)

data class LoadedModel(
    val meta: ExportMeta,
    val localGlbFile: File,
    val fromOfflineCache: Boolean,
)

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}
