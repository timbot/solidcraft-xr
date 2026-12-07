package com.solidcraft.xr.xr

import android.util.Log
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.GltfModel
import androidx.xr.scenecore.GltfModelEntity
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.scene
import com.solidcraft.xr.data.LoadedModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

data class ViewerTransformState(
    val scale: Float = 1f,
    val isOneToOne: Boolean = false,
    val fitScale: Float = 1f,
    val modelExtentMeters: Float = 0.3f,
)

/**
 * Manages the active 3D SolidCraft model in Jetpack SceneCore.
 *
 * Uses a two-level hierarchy inside `session.scene.activitySpace`:
 *   pivotEntity (carries user translation, rotation, and scale)
 *     └── gltfEntity (offset by -modelCenter so rotations & scaling always happen around center)
 *
 * When SolidCraft saves an update, `loadOrSwapModel(..., preservePose = true)` hot-swaps
 * only the child `gltfEntity` while preserving the user's exact pose, rotation, and scale.
 */
class ModelViewerController {
    private var session: Session? = null
    private var pivotEntity: Entity? = null
    private var modelEntity: GltfModelEntity? = null

    private var currentPosition = DEFAULT_POSITION
    private var currentRotation = Quaternion.Identity
    private var currentScale = 1f
    private var computedFitScale = 1f
    private var computedExtentMeters = 0.3f

    private val _transformState = MutableStateFlow(ViewerTransformState())
    val transformState: StateFlow<ViewerTransformState> = _transformState.asStateFlow()

    suspend fun loadOrSwapModel(
        session: Session,
        loaded: LoadedModel,
        preservePose: Boolean,
    ) {
        this.session = session

        val glbBytes = withContext(Dispatchers.IO) {
            loaded.localGlbFile.readBytes()
        }
        val assetKey = "${loaded.meta.id}_${loaded.meta.version}_${System.nanoTime()}.glb"

        val gltfModel = GltfModel.create(session, glbBytes, assetKey)

        withContext(Dispatchers.Main) {
            val pivot = ensurePivot(session)

            val newEntity = GltfModelEntity.create(
                session = session,
                model = gltfModel,
                pose = Pose.Identity,
                parent = pivot,
            )

            // Determine geometric center and extent (prefer SceneCore's actual mesh bbox,
            // falling back to SolidCraft's JSON bbox metadata).
            val (center, extentMeters) = computeCenterAndExtent(loaded)
            computedExtentMeters = extentMeters
            computedFitScale = (TARGET_FIT_EXTENT_METERS / extentMeters).coerceIn(MIN_SCALE, MAX_SCALE)

            // Offset the mesh so its geometric center sits right at the pivot origin
            newEntity.setPose(Pose(Vector3(-center.x, -center.y, -center.z), Quaternion.Identity), Space.PARENT)

            // Swap out previous model cleanly
            modelEntity?.let { old ->
                runCatching { old.parent = null }
            }
            modelEntity = newEntity

            if (!preservePose) {
                currentPosition = DEFAULT_POSITION
                currentRotation = Quaternion.fromEulerAngles(12f, -25f, 0f)
                // If model is already tabletop-sized (15cm..80cm), open at true 1:1 scale!
                // Otherwise auto-fit to ~45cm so tiny parts (e.g. 30mm ball joint) or giant
                // assemblies are immediately comfortable to inspect.
                currentScale = if (extentMeters in 0.15f..0.80f) 1f else computedFitScale
            }

            applyPivotTransform()
            Log.i(
                TAG,
                "Loaded ${loaded.meta.name} (extent=%.3fm, scale=%.2fx, preservePose=%s)"
                    .format(extentMeters, currentScale, preservePose)
            )
        }
    }

    private fun ensurePivot(session: Session): Entity {
        val existing = pivotEntity
        if (existing != null) return existing
        val created = Entity.create(
            session = session,
            name = "SolidCraftModelPivot",
            pose = Pose(currentPosition, currentRotation),
            parent = session.scene.activitySpace,
        )
        pivotEntity = created
        return created
    }

    private fun computeCenterAndExtent(
        loaded: LoadedModel,
    ): Pair<Vector3, Float> {
        val metaBox = loaded.meta.bboxMm
        if (metaBox != null) {
            val (cx, cy, cz) = metaBox.gltfCenterMeters()
            return Vector3(cx, cy, cz) to metaBox.maxExtentMeters
        }
        return Vector3.Zero to 0.3f
    }

    fun translateBy(delta: Vector3) {
        currentPosition = Vector3(
            (currentPosition.x + delta.x).coerceIn(-6f, 6f),
            (currentPosition.y + delta.y).coerceIn(-3f, 3f),
            (currentPosition.z + delta.z).coerceIn(-8f, 4f),
        )
        applyPivotTransform()
    }

    fun rotateByWorld(deltaRotation: Quaternion) {
        currentRotation = normalizeQuat(deltaRotation * currentRotation)
        applyPivotTransform()
    }

    fun orbitYawPitch(yawDegrees: Float, pitchDegrees: Float) {
        val qYaw = Quaternion.fromAxisAngle(Vector3.Up, yawDegrees)
        val qPitch = Quaternion.fromAxisAngle(Vector3.Right, pitchDegrees)
        currentRotation = normalizeQuat(qYaw * qPitch * currentRotation)
        applyPivotTransform()
    }

    fun scaleBy(factor: Float) {
        if (!factor.isFinite() || factor <= 0f) return
        currentScale = (currentScale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        applyPivotTransform()
    }

    fun setScaleOneToOne() {
        currentScale = 1f
        applyPivotTransform()
    }

    fun setScaleFit() {
        currentScale = computedFitScale
        applyPivotTransform()
    }

    fun resetPose() {
        currentPosition = DEFAULT_POSITION
        currentRotation = Quaternion.fromEulerAngles(12f, -25f, 0f)
        currentScale = if (computedExtentMeters in 0.15f..0.80f) 1f else computedFitScale
        applyPivotTransform()
    }

    fun applyTransform(position: Vector3, rotation: Quaternion, scale: Float) {
        currentPosition = Vector3(
            position.x.coerceIn(-6f, 6f),
            position.y.coerceIn(-3f, 3f),
            position.z.coerceIn(-8f, 4f),
        )
        currentRotation = normalizeQuat(rotation)
        currentScale = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        applyPivotTransform()
    }

    fun getCurrentPose(): Triple<Vector3, Quaternion, Float> =
        Triple(currentPosition, currentRotation, currentScale)

    private fun applyPivotTransform() {
        val pivot = pivotEntity ?: return
        runCatching {
            pivot.setPose(Pose(currentPosition, currentRotation), Space.PARENT)
            pivot.setScale(currentScale, Space.PARENT)
        }.onFailure { err ->
            Log.w(TAG, "Failed updating pivot transform: ${err.message}")
        }
        _transformState.value = ViewerTransformState(
            scale = currentScale,
            isOneToOne = abs(currentScale - 1f) < 0.03f,
            fitScale = computedFitScale,
            modelExtentMeters = computedExtentMeters,
        )
    }

    fun clear() {
        runCatching { modelEntity?.parent = null }
        modelEntity = null
        runCatching { pivotEntity?.parent = null }
        pivotEntity = null
        session = null
    }

    private fun normalizeQuat(q: Quaternion): Quaternion {
        val len = kotlin.math.sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w)
        if (len < 1e-6f || !len.isFinite()) return Quaternion.Identity
        return Quaternion(q.x / len, q.y / len, q.z / len, q.w / len)
    }

    companion object {
        private const val TAG = "ModelViewerController"
        private val DEFAULT_POSITION = Vector3(0f, -0.05f, -0.85f)
        private const val TARGET_FIT_EXTENT_METERS = 0.45f
        private const val MIN_SCALE = 0.04f
        private const val MAX_SCALE = 30f
    }
}
