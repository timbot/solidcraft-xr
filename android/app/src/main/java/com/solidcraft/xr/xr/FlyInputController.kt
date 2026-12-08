package com.solidcraft.xr.xr

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.xr.runtime.math.Vector3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Smooth 6DoF fly-around & orbit controls for Bluetooth gamepads, keyboard, and Aura puck touchpad.
 *
 * Gamepad mapping:
 * - Left stick: Fly forward/back/strafe around the model (shifts model opposite to virtual flight)
 * - Right stick: Orbit yaw & pitch around model center
 * - L2 / R2 triggers: Fly down / up
 * - L1 / R1 bumpers: Scale down / up
 * - Y: Reset pose | X: Toggle 1:1 scale | B: Return to Home Space
 */
class FlyInputController(
    private val viewerController: ModelViewerController,
    private val onToggleOneToOne: () -> Unit,
    private val onReturnHome: () -> Unit,
) {
    private var moveX = 0f
    private var moveY = 0f
    private var moveZ = 0f
    private var orbitYaw = 0f
    private var orbitPitch = 0f
    private var scaleAxis = 0f

    private var tickJob: Job? = null
    private val heldKeys = mutableSetOf<Int>()
    var isLocked: Boolean = false

    fun start(scope: CoroutineScope) {
        stop()
        tickJob = scope.launch(Dispatchers.Main) {
            val dt = 1f / 60f
            while (isActive) {
                stepFrame(dt)
                delay(16L)
            }
        }
    }

    fun stop() {
        tickJob?.cancel()
        tickJob = null
        heldKeys.clear()
        moveX = 0f
        moveY = 0f
        moveZ = 0f
        orbitYaw = 0f
        orbitPitch = 0f
        scaleAxis = 0f
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val isJoystick = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        val isGamepad = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (!isJoystick && !isGamepad) return false
        if (event.action != MotionEvent.ACTION_MOVE) return false

        val lx = deadzone(event.getAxisValue(MotionEvent.AXIS_X))
        val ly = deadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        val rx = deadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        val ry = deadzone(event.getAxisValue(MotionEvent.AXIS_RZ))
        val lTrigger = deadzone(event.getAxisValue(MotionEvent.AXIS_LTRIGGER))
        val rTrigger = deadzone(event.getAxisValue(MotionEvent.AXIS_RTRIGGER))

        // Virtual flight: pushing left stick forward moves the model toward you (+Z)
        moveX = -lx
        moveZ = -ly
        moveY = lTrigger - rTrigger
        orbitYaw = rx
        orbitPitch = ry
        return true
    }

    fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> {
                onReturnHome()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_R -> {
                viewerController.resetPose()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_1 -> {
                onToggleOneToOne()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_MINUS -> {
                heldKeys.add(keyCode)
                return true
            }
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS -> {
                heldKeys.add(keyCode)
                return true
            }
            KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_D,
            KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_E,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                heldKeys.add(keyCode)
                return true
            }
        }
        return false
    }

    fun onKeyUp(keyCode: Int): Boolean {
        return heldKeys.remove(keyCode)
    }

    private fun stepFrame(dt: Float) {
        if (isLocked) return
        var kx = 0f
        var ky = 0f
        var kz = 0f
        var kyaw = 0f
        var kpitch = 0f
        var kscale = 0f

        if (KeyEvent.KEYCODE_W in heldKeys) kz += 1f
        if (KeyEvent.KEYCODE_S in heldKeys) kz -= 1f
        if (KeyEvent.KEYCODE_A in heldKeys) kx += 1f
        if (KeyEvent.KEYCODE_D in heldKeys) kx -= 1f
        if (KeyEvent.KEYCODE_E in heldKeys) ky -= 1f
        if (KeyEvent.KEYCODE_Q in heldKeys) ky += 1f

        if (KeyEvent.KEYCODE_DPAD_LEFT in heldKeys) kyaw -= 1f
        if (KeyEvent.KEYCODE_DPAD_RIGHT in heldKeys) kyaw += 1f
        if (KeyEvent.KEYCODE_DPAD_UP in heldKeys) kpitch -= 1f
        if (KeyEvent.KEYCODE_DPAD_DOWN in heldKeys) kpitch += 1f

        if (KeyEvent.KEYCODE_BUTTON_R1 in heldKeys || KeyEvent.KEYCODE_EQUALS in heldKeys || KeyEvent.KEYCODE_PLUS in heldKeys) {
            kscale += 1f
        }
        if (KeyEvent.KEYCODE_BUTTON_L1 in heldKeys || KeyEvent.KEYCODE_MINUS in heldKeys) {
            kscale -= 1f
        }

        val tx = (moveX + kx) * FLY_SPEED_MPS * dt
        val ty = (moveY + ky) * FLY_SPEED_MPS * dt
        val tz = (moveZ + kz) * FLY_SPEED_MPS * dt
        if (tx != 0f || ty != 0f || tz != 0f) {
            viewerController.translateBy(Vector3(tx, ty, tz))
        }

        val yaw = (orbitYaw + kyaw) * ORBIT_DEG_PER_SEC * dt
        val pitch = (orbitPitch + kpitch) * ORBIT_DEG_PER_SEC * dt
        if (yaw != 0f || pitch != 0f) {
            viewerController.orbitYawPitch(yaw, pitch)
        }

        val s = scaleAxis + kscale
        if (s != 0f) {
            viewerController.scaleBy(1f + s * SCALE_SPEED * dt)
        }
    }

    private fun deadzone(value: Float): Float = if (abs(value) < 0.14f) 0f else value

    companion object {
        private const val FLY_SPEED_MPS = 0.85f
        private const val ORBIT_DEG_PER_SEC = 85f
        private const val SCALE_SPEED = 1.1f
    }
}
