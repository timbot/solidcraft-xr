package com.solidcraft.xr.xr

import android.util.Log
import androidx.xr.arcore.Hand
import androidx.xr.arcore.HandJointType
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.HandTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionConfigureSuccess
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.scene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

data class HandGestureStatus(
    val trackingConfigured: Boolean = false,
    val leftTracked: Boolean = false,
    val rightTracked: Boolean = false,
    val leftPinching: Boolean = false,
    val rightPinching: Boolean = false,
    val activeMode: String = "Idle",
)

/**
 * Dual-hand and single-hand spatial gesture controller powered by ARCore for Jetpack XR (`Hand`).
 *
 * - **Single-hand pinch + drag:** Moves the 3D model smoothly in space (1.35x reach amplification).
 * - **Dual-hand pinch (both hands):**
 *     • Spread / bring hands together -> smooth uniform scale
 *     • Turn / tilt both hands like a wheel -> full 3D rotation around the model center
 *     • Move both hands together -> smooth 3D translation / fly-pan
 */
class DualHandGestureController(
    private val viewerController: ModelViewerController,
) {
    private val _status = MutableStateFlow(HandGestureStatus())
    val status: StateFlow<HandGestureStatus> = _status.asStateFlow()

    private var loopJob: Job? = null
    private var leftPinching = false
    private var rightPinching = false

    // Tracking previous frame state for incremental manipulation
    private var prevSinglePos: Vector3? = null
    private var prevTwoMid: Vector3? = null
    private var prevTwoVec: Vector3? = null
    private var prevTwoDist: Float? = null

    // Suppression while user is dragging or pointing at the floating HUD panel
    private val suppressReasons = mutableSetOf<String>()
    private var suppressUntilMs: Long = 0L

    fun setSuppressed(reason: String, active: Boolean) {
        if (active) {
            suppressReasons.add(reason)
            resetAnchors()
        } else if (suppressReasons.remove(reason)) {
            // Brief cooldown after releasing the HUD so stray release motion never nudges the model
            suppressUntilMs = android.os.SystemClock.uptimeMillis() + HUD_RELEASE_COOLDOWN_MS
            resetAnchors()
        }
    }

    private fun isCurrentlySuppressed(): Boolean =
        suppressReasons.isNotEmpty() || android.os.SystemClock.uptimeMillis() < suppressUntilMs

    private fun resetAnchors() {
        prevSinglePos = null
        prevTwoMid = null
        prevTwoVec = null
        prevTwoDist = null
    }

    fun start(scope: CoroutineScope, session: Session) {
        stop()

        // Attempt to configure hand tracking on the active session
        val configured = runCatching {
            val newConfig = session.config.copy(handTracking = HandTrackingMode.BOTH)
            val result = session.configure(newConfig)
            result is SessionConfigureSuccess
        }.getOrElse { err ->
            Log.w(TAG, "Could not enable HandTrackingMode.BOTH: ${err.message}")
            false
        }

        val leftHand = runCatching { Hand.left(session) }.getOrNull()
        val rightHand = runCatching { Hand.right(session) }.getOrNull()

        if (!configured || (leftHand == null && rightHand == null)) {
            Log.w(TAG, "Hand tracking unavailable (configured=$configured, left=$leftHand, right=$rightHand)")
            _status.value = HandGestureStatus(trackingConfigured = false, activeMode = "Unavailable")
            return
        }

        _status.value = HandGestureStatus(trackingConfigured = true, activeMode = "Ready")

        loopJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                processHands(session, leftHand, rightHand)
                delay(16L) // ~60 Hz gesture polling
            }
        }
    }

    private fun processHands(session: Session, leftHand: Hand?, rightHand: Hand?) {
        val leftState = leftHand?.state?.value
        val rightState = rightHand?.state?.value

        val leftTracked = leftState?.trackingState == TrackingState.TRACKING
        val rightTracked = rightState?.trackingState == TrackingState.TRACKING

        val leftPinchPos = if (leftTracked) {
            extractPinchPosition(session, leftState, currentlyPinching = leftPinching).also { pos ->
                leftPinching = pos != null
            }
        } else {
            leftPinching = false
            null
        }

        val rightPinchPos = if (rightTracked) {
            extractPinchPosition(session, rightState, currentlyPinching = rightPinching).also { pos ->
                rightPinching = pos != null
            }
        } else {
            rightPinching = false
            null
        }

        val modeLabel: String
        when {
            isCurrentlySuppressed() -> {
                modeLabel = "HUD Active"
                resetAnchors()
            }

            leftPinchPos != null && rightPinchPos != null -> {
                // Dual-hand gesture: simultaneous pan + scale + 3D steering rotation
                modeLabel = "2-Hand Rotate & Scale"
                prevSinglePos = null

                val mid = Vector3(
                    (leftPinchPos.x + rightPinchPos.x) * 0.5f,
                    (leftPinchPos.y + rightPinchPos.y) * 0.5f,
                    (leftPinchPos.z + rightPinchPos.z) * 0.5f,
                )
                val vec = rightPinchPos - leftPinchPos
                val dist = vec.length

                val pMid = prevTwoMid
                val pVec = prevTwoVec
                val pDist = prevTwoDist

                if (pMid != null && pVec != null && pDist != null && dist > 0.04f && pDist > 0.04f) {
                    // 1. Midpoint pan
                    val deltaMove = (mid - pMid) * TWO_HAND_PAN_GAIN
                    if (deltaMove.length < 0.35f) {
                        viewerController.translateBy(deltaMove)
                    }

                    // 2. Pinch spread/contract -> scale
                    val scaleFactor = (dist / pDist).coerceIn(0.85f, 1.18f)
                    viewerController.scaleBy(scaleFactor)

                    // 3. Two-hand steering vector rotation -> 3D rotation
                    val deltaRot = Quaternion.fromRotation(pVec, vec)
                    viewerController.rotateByWorld(deltaRot)
                }

                prevTwoMid = mid
                prevTwoVec = vec
                prevTwoDist = dist
            }

            leftPinchPos != null || rightPinchPos != null -> {
                // Single-hand pinch: crisp 3D grab & move
                modeLabel = "1-Hand Grab & Move"
                prevTwoMid = null
                prevTwoVec = null
                prevTwoDist = null

                val pos = leftPinchPos ?: rightPinchPos!!
                val prev = prevSinglePos
                if (prev != null) {
                    val delta = (pos - prev) * SINGLE_HAND_MOVE_GAIN
                    if (delta.length < 0.35f) {
                        viewerController.translateBy(delta)
                    }
                }
                prevSinglePos = pos
            }

            else -> {
                modeLabel = if (leftTracked || rightTracked) "Hands Ready" else "Show Hands"
                prevSinglePos = null
                prevTwoMid = null
                prevTwoVec = null
                prevTwoDist = null
            }
        }

        val current = _status.value
        if (current.leftTracked != leftTracked ||
            current.rightTracked != rightTracked ||
            current.leftPinching != leftPinching ||
            current.rightPinching != rightPinching ||
            current.activeMode != modeLabel
        ) {
            _status.value = HandGestureStatus(
                trackingConfigured = true,
                leftTracked = leftTracked,
                rightTracked = rightTracked,
                leftPinching = leftPinching,
                rightPinching = rightPinching,
                activeMode = modeLabel,
            )
        }
    }

    private fun extractPinchPosition(
        session: Session,
        state: Hand.State,
        currentlyPinching: Boolean,
    ): Vector3? {
        val joints = state.handJoints
        val thumb = joints[HandJointType.THUMB_TIP]?.translation ?: return null
        val index = joints[HandJointType.INDEX_TIP]?.translation ?: return null

        val dx = thumb.x - index.x
        val dy = thumb.y - index.y
        val dz = thumb.z - index.z
        val dist = sqrt(dx * dx + dy * dy + dz * dz)

        val threshold = if (currentlyPinching) PINCH_RELEASE_METERS else PINCH_ENGAGE_METERS
        if (dist > threshold) return null

        val midPerception = Vector3(
            (thumb.x + index.x) * 0.5f,
            (thumb.y + index.y) * 0.5f,
            (thumb.z + index.z) * 0.5f,
        )

        return runCatching {
            session.scene.perceptionSpace.transformPositionTo(
                midPerception,
                session.scene.activitySpace,
            )
        }.getOrDefault(midPerception)
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        leftPinching = false
        rightPinching = false
        suppressReasons.clear()
        suppressUntilMs = 0L
        resetAnchors()
    }

    companion object {
        private const val TAG = "DualHandGesture"
        private const val PINCH_ENGAGE_METERS = 0.026f
        private const val PINCH_RELEASE_METERS = 0.042f
        private const val SINGLE_HAND_MOVE_GAIN = 1.4f
        private const val TWO_HAND_PAN_GAIN = 1.2f
        private const val HUD_RELEASE_COOLDOWN_MS = 280L
    }
}
