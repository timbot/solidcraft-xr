package com.solidcraft.xr.xr

import android.util.Log
import androidx.xr.arcore.Anchor
import androidx.xr.arcore.AnchorCreateSuccess
import androidx.xr.arcore.Plane
import androidx.xr.arcore.PlaneLabel
import androidx.xr.arcore.PlaneType
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.AnchorSpace
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.GltfModel
import androidx.xr.scenecore.GltfModelEntity
import androidx.xr.scenecore.ScenePose
import androidx.xr.scenecore.Space
import androidx.xr.scenecore.scene
import com.solidcraft.xr.data.LoadedModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

enum class FloorPlantStatus {
    FLOATING,
    SCANNING,
    PLANTED,
    UNAVAILABLE,
}

data class ViewerTransformState(
    val scale: Float = 1f,
    val isOneToOne: Boolean = false,
    val fitScale: Float = 1f,
    val modelExtentMeters: Float = 0.3f,
    val isLocked: Boolean = false,
    val floorStatus: FloorPlantStatus = FloorPlantStatus.FLOATING,
    val floorMessage: String? = null,
) {
    val isPlantedOnFloor: Boolean get() = floorStatus == FloorPlantStatus.PLANTED
}

/**
 * Manages the active 3D SolidCraft model in Jetpack SceneCore.
 *
 * Uses a two-level hierarchy inside either `session.scene.activitySpace` (floating)
 * or a floor-locked `AnchorSpace` (planted):
 *   pivotEntity (carries user translation, rotation, and scale)
 *     └── gltfEntity (offset by -modelCenter so rotations & scaling happen around center)
 *
 * When planted on a floor surface:
 * - `pivotEntity` is parented to a real-world `AnchorSpace` anchored on a detected floor plane.
 * - Its vertical offset is continuously locked to `bottomOffsetMeters * currentScale` so the
 *   base of the CAD model sits flush on the floor even as you scale (e.g., Fit <-> 1:1).
 * - Translations slide across the floor plane and rotations spin around world-up (yaw).
 */
class ModelViewerController {
    private var session: Session? = null
    private var pivotEntity: Entity? = null
    private var modelEntity: GltfModelEntity? = null

    private var floorAnchorSpace: AnchorSpace? = null
    private var floorAnchor: Anchor? = null
    private var floorScanJob: Job? = null

    private var currentPosition = DEFAULT_POSITION
    private var currentRotation = Quaternion.Identity
    private var currentScale = 1f
    private var computedFitScale = 1f
    private var computedExtentMeters = 0.3f
    private var bottomOffsetMeters = 0.15f

    private var floorStatus = FloorPlantStatus.FLOATING
    private var floorMessage: String? = null
    private var isLocked = false

    private val _transformState = MutableStateFlow(ViewerTransformState())
    val transformState: StateFlow<ViewerTransformState> = _transformState.asStateFlow()

    fun setLocked(locked: Boolean) {
        isLocked = locked
        emitTransformState()
    }

    fun toggleLocked(): Boolean {
        isLocked = !isLocked
        emitTransformState()
        return isLocked
    }

    fun isPlantedOnFloor(): Boolean = floorStatus == FloorPlantStatus.PLANTED && floorAnchorSpace != null

    /**
     * Returns the ScenePose coordinate frame in which `pivotEntity` currently lives,
     * so hand gestures transform into the exact same space whether floating or floor-planted.
     */
    fun activeReferenceSpace(session: Session): ScenePose =
        floorAnchorSpace ?: session.scene.activitySpace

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
            if (!preservePose) {
                releaseFloorAnchorOnly()
                floorStatus = FloorPlantStatus.FLOATING
                floorMessage = null
            }

            val pivot = ensurePivot(session)

            val newEntity = GltfModelEntity.create(
                session = session,
                model = gltfModel,
                pose = Pose.Identity,
                parent = pivot,
            )

            val (center, maxExtentMeters, meanExtentMeters, bottomOffset) = computeGeometryMetrics(loaded)
            computedExtentMeters = maxExtentMeters
            bottomOffsetMeters = bottomOffset
            // Size generously to fill the viewport (~1.75m mean span, capped at ~2.6m max span)
            // so flat assemblies (like the screen press) aren't shrunk tiny by one thin axis,
            // while tall assemblies (like a 5.8m rocket engine) still frame cleanly.
            val byMean = TARGET_FIT_MEAN_METERS / meanExtentMeters
            val byMax = TARGET_FIT_MAX_METERS / maxExtentMeters
            computedFitScale = minOf(byMean, byMax).coerceIn(MIN_SCALE, MAX_SCALE)

            // Offset the mesh so its geometric center sits right at the pivot origin
            newEntity.setPose(Pose(Vector3(-center.x, -center.y, -center.z), Quaternion.Identity), Space.PARENT)

            // Swap out previous model cleanly
            modelEntity?.let { old ->
                runCatching { old.parent = null }
            }
            modelEntity = newEntity

            if (!preservePose) {
                currentScale = computedFitScale
                currentPosition = defaultPositionForScale(maxExtentMeters, currentScale)
                currentRotation = Quaternion.fromEulerAngles(12f, -25f, 0f)
            } else if (isPlantedOnFloor()) {
                // Keep bottom flush on the floor after hot-reload if model height changed
                currentPosition = Vector3(currentPosition.x, bottomOffsetMeters * currentScale, currentPosition.z)
            }

            applyPivotTransform()
            Log.i(
                TAG,
                "Loaded ${loaded.meta.name} (max=%.3fm, mean=%.3fm, bottom=%.3fm, scale=%.2fx, pos=(%.2f,%.2f,%.2f))"
                    .format(
                        maxExtentMeters,
                        meanExtentMeters,
                        bottomOffset,
                        currentScale,
                        currentPosition.x,
                        currentPosition.y,
                        currentPosition.z,
                    )
            )
        }
    }

    /**
     * Scans for a detected floor plane using ARCore for Jetpack XR (`Plane.subscribe`)
     * and anchors the model flush on that surface via `AnchorSpace`.
     */
    fun plantOnFloor(
        scope: CoroutineScope,
        session: Session,
        planeTrackingEnabled: Boolean,
        onStatusMessage: (String) -> Unit = {},
    ) {
        this.session = session
        floorScanJob?.cancel()

        if (!planeTrackingEnabled) {
            floorStatus = FloorPlantStatus.UNAVAILABLE
            floorMessage = "Floor tracking unavailable on this device"
            emitTransformState()
            onStatusMessage(floorMessage!!)
            return
        }

        floorStatus = FloorPlantStatus.SCANNING
        floorMessage = "Scanning floor..."
        emitTransformState()
        onStatusMessage(floorMessage!!)

        floorScanJob = scope.launch(Dispatchers.Main) {
            try {
                val startMs = android.os.SystemClock.uptimeMillis()
                val planesFlow = runCatching { Plane.subscribe(session) }.getOrNull()
                if (planesFlow == null) {
                    floorStatus = FloorPlantStatus.UNAVAILABLE
                    floorMessage = "Plane detection unsupported"
                    emitTransformState()
                    onStatusMessage(floorMessage!!)
                    return@launch
                }

                // Desired XZ position in perception space based on where the model currently floats
                val desiredPerceptionPos = runCatching {
                    activeReferenceSpace(session).transformPositionTo(
                        currentPosition,
                        session.scene.perceptionSpace,
                    )
                }.getOrDefault(Vector3(0f, 0f, -1.2f))

                var planted = false
                withTimeoutOrNull(FLOOR_SCAN_TIMEOUT_MS) {
                    planesFlow.collect { planes ->
                        val elapsed = android.os.SystemClock.uptimeMillis() - startMs
                        val picked = selectFloorPlane(
                            planes = planes,
                            desiredPos = desiredPerceptionPos,
                            allowFallbackHorizontal = elapsed >= FLOOR_LABEL_WAIT_MS,
                        )
                        if (picked != null) {
                            val (plane, state, isExplicitFloor) = picked
                            val ok = attachPivotToFloorPlane(
                                session = session,
                                plane = plane,
                                planeState = state,
                                desiredPos = desiredPerceptionPos,
                                isExplicitFloor = isExplicitFloor,
                            )
                            if (ok) {
                                planted = true
                                val msg = if (isExplicitFloor) {
                                    "Planted on floor"
                                } else {
                                    "Planted on horizontal surface"
                                }
                                onStatusMessage(msg)
                                throw FloorPlantedSignal()
                            }
                        }
                    }
                }

                if (!planted) {
                    floorStatus = FloorPlantStatus.FLOATING
                    floorMessage = "No floor found"
                    emitTransformState()
                    onStatusMessage(floorMessage!!)
                }
            } catch (_: FloorPlantedSignal) {
                // Successfully planted!
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                Log.e(TAG, "Floor planting failed", err)
                floorStatus = FloorPlantStatus.FLOATING
                floorMessage = "Floor plant failed: ${err.message}"
                emitTransformState()
                onStatusMessage(floorMessage!!)
            }
        }
    }

    fun cancelFloorScan() {
        floorScanJob?.cancel()
        floorScanJob = null
        if (floorStatus == FloorPlantStatus.SCANNING) {
            floorStatus = FloorPlantStatus.FLOATING
            floorMessage = null
            emitTransformState()
        }
    }

    fun unplantFromFloor() {
        floorScanJob?.cancel()
        floorScanJob = null
        val activeSession = session
        val pivot = pivotEntity
        val anchorSpace = floorAnchorSpace

        if (activeSession != null && pivot != null && anchorSpace != null) {
            // Preserve the exact physical world pose when detaching back to ActivitySpace
            val activityPose = runCatching {
                anchorSpace.transformPoseTo(
                    Pose(currentPosition, currentRotation),
                    activeSession.scene.activitySpace,
                )
            }.getOrNull()

            runCatching {
                pivot.parent = activeSession.scene.activitySpace
            }
            if (activityPose != null) {
                currentPosition = activityPose.translation
                currentRotation = normalizeQuat(activityPose.rotation)
            }
        }

        releaseFloorAnchorOnly()
        floorStatus = FloorPlantStatus.FLOATING
        floorMessage = null
        applyPivotTransform()
    }

    private data class PickedPlane(
        val plane: Plane,
        val state: Plane.State,
        val isExplicitFloor: Boolean,
    )

    private fun selectFloorPlane(
        planes: Collection<Plane>,
        desiredPos: Vector3,
        allowFallbackHorizontal: Boolean,
    ): PickedPlane? {
        val upwardPlanes = planes.mapNotNull { p ->
            val st = p.state.value
            if (st.trackingState == TrackingState.TRACKING &&
                st.subsumedBy == null &&
                p.type == PlaneType.HORIZONTAL_UPWARD_FACING
            ) {
                p to st
            } else {
                null
            }
        }
        if (upwardPlanes.isEmpty()) return null

        // 1. Prefer planes explicitly labeled FLOOR, picking closest horizontally to the model
        val floorPlanes = upwardPlanes.filter { (_, st) -> st.label == PlaneLabel.FLOOR }
        if (floorPlanes.isNotEmpty()) {
            val best = floorPlanes.minByOrNull { (_, st) ->
                val c = st.centerPose.translation
                hypot(c.x - desiredPos.x, c.z - desiredPos.z)
            }!!
            return PickedPlane(best.first, best.second, isExplicitFloor = true)
        }

        // 2. Fallback: lowest upward-facing horizontal plane (excluding tabletops if a lower plane exists)
        if (!allowFallbackHorizontal) return null
        val nonTables = upwardPlanes.filter { (_, st) -> st.label != PlaneLabel.TABLE }
        val candidates = nonTables.ifEmpty { upwardPlanes }
        val lowest = candidates.minByOrNull { (_, st) -> st.centerPose.translation.y } ?: return null
        return PickedPlane(lowest.first, lowest.second, isExplicitFloor = false)
    }

    private fun attachPivotToFloorPlane(
        session: Session,
        plane: Plane,
        planeState: Plane.State,
        desiredPos: Vector3,
        isExplicitFloor: Boolean,
    ): Boolean {
        val pivot = ensurePivot(session)
        val floorY = planeState.centerPose.translation.y

        // Drop straight down vertically from where the model currently is onto the floor height.
        // Anchor.create(session, pose) takes perception-space coordinates directly, with +Y strictly world-up.
        val targetX = desiredPos.x
        val targetZ = desiredPos.z
        val perceptionAnchorPose = Pose(Vector3(targetX, floorY, targetZ), Quaternion.Identity)

        val anchorResult = runCatching { Anchor.create(session, perceptionAnchorPose) }
            .getOrNull()
            ?.takeIf { it is AnchorCreateSuccess }
            ?: runCatching {
                // Plane.createAnchor takes a plane-local pose relative to centerPose
                val localPose = planeState.centerPose.inverse.compose(perceptionAnchorPose)
                plane.createAnchor(localPose)
            }.getOrNull()

        val newAnchor = (anchorResult as? AnchorCreateSuccess)?.anchor ?: return false
        val newAnchorSpace = runCatching { AnchorSpace.create(session, newAnchor) }.getOrNull()
        if (newAnchorSpace == null) {
            runCatching { newAnchor.detach() }
            return false
        }

        // Preserve current yaw around vertical axis while leveling pitch/roll flat onto the floor
        val yawDeg = extractYawDegrees(currentRotation)

        releaseFloorAnchorOnly()
        floorAnchor = newAnchor
        floorAnchorSpace = newAnchorSpace

        pivot.parent = newAnchorSpace
        currentPosition = Vector3(0f, bottomOffsetMeters * currentScale, 0f)
        currentRotation = Quaternion.fromAxisAngle(Vector3.Up, yawDeg)
        floorStatus = FloorPlantStatus.PLANTED
        floorMessage = "Planted"
        applyPivotTransform()
        Log.i(
            TAG,
            "Planted directly below model (explicitFloor=%s) at perception (%.2f, %.2f, %.2f), baseOffset=%.3fm, scale=%.2fx"
                .format(isExplicitFloor, targetX, floorY, targetZ, bottomOffsetMeters * currentScale, currentScale)
        )
        return true
    }

    private fun releaseFloorAnchorOnly() {
        floorAnchorSpace?.let { space ->
            runCatching { space.parent = null }
        }
        floorAnchorSpace = null
        floorAnchor?.let { anchor ->
            runCatching { anchor.detach() }
        }
        floorAnchor = null
    }

    private fun ensurePivot(session: Session): Entity {
        val existing = pivotEntity
        if (existing != null) return existing
        val parent: Entity = floorAnchorSpace ?: session.scene.activitySpace
        val created = Entity.create(
            session = session,
            name = "SolidCraftModelPivot",
            pose = Pose(currentPosition, currentRotation),
            parent = parent,
        )
        pivotEntity = created
        return created
    }

    private data class GeometryMetrics(
        val center: Vector3,
        val maxExtentMeters: Float,
        val meanExtentMeters: Float,
        val bottomOffsetMeters: Float,
    )

    private fun computeGeometryMetrics(loaded: LoadedModel): GeometryMetrics {
        val metaBox = loaded.meta.bboxMm
        if (metaBox != null) {
            val (cx, cy, cz) = metaBox.gltfCenterMeters()
            return GeometryMetrics(
                center = Vector3(cx, cy, cz),
                maxExtentMeters = metaBox.maxExtentMeters,
                meanExtentMeters = metaBox.meanExtentMeters,
                bottomOffsetMeters = metaBox.gltfBottomOffsetMeters(),
            )
        }
        return GeometryMetrics(Vector3.Zero, 0.3f, 0.3f, 0.15f)
    }

    fun translateBy(delta: Vector3) {
        if (isPlantedOnFloor()) {
            // Slide horizontally along the floor surface while staying flush on the floor
            currentPosition = Vector3(
                (currentPosition.x + delta.x).coerceIn(-5f, 5f),
                bottomOffsetMeters * currentScale,
                (currentPosition.z + delta.z).coerceIn(-5f, 5f),
            )
        } else {
            currentPosition = Vector3(
                (currentPosition.x + delta.x).coerceIn(-6f, 6f),
                (currentPosition.y + delta.y).coerceIn(-3f, 3f),
                (currentPosition.z + delta.z).coerceIn(-8f, 4f),
            )
        }
        applyPivotTransform()
    }

    fun rotateByWorld(deltaRotation: Quaternion) {
        if (isPlantedOnFloor()) {
            // Keep model level on the floor; apply only the horizontal yaw component
            val deltaYaw = extractYawDegrees(deltaRotation)
            val qYaw = Quaternion.fromAxisAngle(Vector3.Up, deltaYaw)
            currentRotation = normalizeQuat(qYaw * currentRotation)
        } else {
            currentRotation = normalizeQuat(deltaRotation * currentRotation)
        }
        applyPivotTransform()
    }

    fun orbitYawPitch(yawDegrees: Float, pitchDegrees: Float) {
        val qYaw = Quaternion.fromAxisAngle(Vector3.Up, yawDegrees)
        if (isPlantedOnFloor()) {
            currentRotation = normalizeQuat(qYaw * currentRotation)
        } else {
            val qPitch = Quaternion.fromAxisAngle(Vector3.Right, pitchDegrees)
            currentRotation = normalizeQuat(qYaw * qPitch * currentRotation)
        }
        applyPivotTransform()
    }

    fun scaleBy(factor: Float) {
        if (!factor.isFinite() || factor <= 0f) return
        currentScale = (currentScale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        if (isPlantedOnFloor()) {
            currentPosition = Vector3(currentPosition.x, bottomOffsetMeters * currentScale, currentPosition.z)
        }
        applyPivotTransform()
    }

    fun setScaleOneToOne() {
        currentScale = 1f
        if (isPlantedOnFloor()) {
            currentPosition = Vector3(currentPosition.x, bottomOffsetMeters * currentScale, currentPosition.z)
        }
        applyPivotTransform()
    }

    fun setScaleFit() {
        currentScale = computedFitScale
        if (isPlantedOnFloor()) {
            currentPosition = Vector3(currentPosition.x, bottomOffsetMeters * currentScale, currentPosition.z)
        }
        applyPivotTransform()
    }

    fun resetPose() {
        if (isPlantedOnFloor()) {
            unplantFromFloor()
        } else {
            cancelFloorScan()
        }
        currentScale = computedFitScale
        currentPosition = defaultPositionForScale(computedExtentMeters, currentScale)
        currentRotation = Quaternion.fromEulerAngles(12f, -25f, 0f)
        applyPivotTransform()
    }

    /**
     * Places the model behind and slightly above the foreground HUD panel (which sits at
     * ~z=+0.42m, y=-0.38m in ActivitySpace) so large models never swallow the control pane.
     */
    private fun defaultPositionForScale(extentMeters: Float, scale: Float): Vector3 {
        val scaledRadius = (extentMeters * scale) * 0.5f
        val z = (HUD_CLEAR_Z_METERS - scaledRadius).coerceIn(-1.10f, 0.15f)
        return Vector3(0f, DEFAULT_MODEL_Y_METERS, z)
    }

    private fun applyPivotTransform() {
        val pivot = pivotEntity
        if (pivot != null) {
            runCatching {
                pivot.setPose(Pose(currentPosition, currentRotation), Space.PARENT)
                pivot.setScale(currentScale, Space.PARENT)
            }.onFailure { err ->
                Log.w(TAG, "Failed updating pivot transform: ${err.message}")
            }
        }
        emitTransformState()
    }

    private fun emitTransformState() {
        _transformState.value = ViewerTransformState(
            scale = currentScale,
            isOneToOne = abs(currentScale - 1f) < 0.03f,
            fitScale = computedFitScale,
            modelExtentMeters = computedExtentMeters,
            isLocked = isLocked,
            floorStatus = floorStatus,
            floorMessage = floorMessage,
        )
    }

    fun clear() {
        floorScanJob?.cancel()
        floorScanJob = null
        runCatching { modelEntity?.parent = null }
        modelEntity = null
        runCatching { pivotEntity?.parent = null }
        pivotEntity = null
        releaseFloorAnchorOnly()
        isLocked = false
        floorStatus = FloorPlantStatus.FLOATING
        floorMessage = null
        session = null
        emitTransformState()
    }

    private fun extractYawDegrees(q: Quaternion): Float {
        val sinyCosp = 2f * (q.w * q.y + q.x * q.z)
        val cosyCosp = 1f - 2f * (q.y * q.y + q.z * q.z)
        return Math.toDegrees(atan2(sinyCosp.toDouble(), cosyCosp.toDouble())).toFloat()
    }

    private fun normalizeQuat(q: Quaternion): Quaternion {
        val len = sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w)
        if (len < 1e-6f || !len.isFinite()) return Quaternion.Identity
        return Quaternion(q.x / len, q.y / len, q.z / len, q.w / len)
    }

    private class FloorPlantedSignal : CancellationException("Model planted on floor")

    companion object {
        private const val TAG = "ModelViewerController"
        private val DEFAULT_POSITION = Vector3(0f, 0.16f, -0.35f)
        private const val DEFAULT_MODEL_Y_METERS = 0.16f
        private const val HUD_CLEAR_Z_METERS = 0.18f
        private const val TARGET_FIT_MEAN_METERS = 1.75f
        private const val TARGET_FIT_MAX_METERS = 2.60f
        private const val MIN_SCALE = 0.04f
        private const val MAX_SCALE = 80f
        private const val FLOOR_SCAN_TIMEOUT_MS = 12_000L
        private const val FLOOR_LABEL_WAIT_MS = 1_800L
    }
}
