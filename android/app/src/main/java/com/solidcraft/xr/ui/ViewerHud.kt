package com.solidcraft.xr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.RotateLeft
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FrontHand
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.solidcraft.xr.data.ConnectionState
import com.solidcraft.xr.data.ExportMeta
import com.solidcraft.xr.xr.HandGestureStatus
import com.solidcraft.xr.xr.ViewerTransformState

@Composable
fun ViewerHud(
    meta: ExportMeta?,
    isLoadingModel: Boolean,
    statusBanner: String?,
    connectionState: ConnectionState,
    transformState: ViewerTransformState,
    handStatus: HandGestureStatus,
    hasHandPermission: Boolean,
    onRequestHandPermission: () -> Unit,
    onScaleOneToOne: () -> Unit,
    onScaleFit: () -> Unit,
    onScaleStep: (Float) -> Unit,
    onRotateYaw: (Float) -> Unit,
    onNudgeDepth: (Float) -> Unit,
    onResetPose: () -> Unit,
    onForceReload: () -> Unit,
    onBackToHome: () -> Unit,
    onHudPointerActive: (Boolean) -> Unit = {},
) {
    var compact by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Color(0xE6101720),
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        when (event.type) {
                            PointerEventType.Enter, PointerEventType.Press -> onHudPointerActive(true)
                            PointerEventType.Exit -> onHudPointerActive(false)
                            PointerEventType.Release -> {
                                // Keep suppressed while still hovered; clear only if no buttons pressed and exited
                                if (event.changes.none { it.pressed }) {
                                    // Stay true if hovering; Exit will clear it. For touch without hover, clear after release.
                                }
                            }
                        }
                    }
                }
            }
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(22.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top bar: Back to Home + Model name + Live badge + Collapse
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    FilledTonalButton(
                        onClick = onBackToHome,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Projects")
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = meta?.name ?: "Loading model...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = buildString {
                            meta?.bboxMm?.let { append(it.formatDimensions()) }
                            if (meta != null) {
                                if (isNotEmpty()) append(" • ")
                                append("${meta.bodyCount} bodies")
                            }
                            if (isNotEmpty()) append(" • ")
                            append(
                                if (transformState.isOneToOne) "Scale 1:1"
                                else "Scale %.2f×".format(transformState.scale)
                            )
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isLoadingModel) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                    LiveStatusChip(connectionState = connectionState, banner = statusBanner)
                    IconButton(onClick = onForceReload) {
                        Icon(Icons.Default.Refresh, contentDescription = "Reload model")
                    }
                    IconButton(onClick = { compact = !compact }) {
                        Icon(
                            if (compact) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                            contentDescription = if (compact) "Expand HUD" else "Collapse HUD",
                        )
                    }
                }
            }

            if (!compact) {
                Spacer(Modifier.height(8.dp))

                // Controls row: Scale + Rotate + Depth + Reset
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val is1to1 = transformState.isOneToOne
                    Button(
                        onClick = onScaleOneToOne,
                        colors = if (is1to1) {
                            ButtonDefaults.buttonColors()
                        } else {
                            ButtonDefaults.filledTonalButtonColors()
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.Straighten, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("1:1")
                    }
                    FilledTonalButton(
                        onClick = onScaleFit,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Fit")
                    }
                    OutlinedButton(
                        onClick = { onScaleStep(0.8f) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.Remove, contentDescription = "Scale down", modifier = Modifier.size(16.dp))
                    }
                    OutlinedButton(
                        onClick = { onScaleStep(1.25f) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Scale up", modifier = Modifier.size(16.dp))
                    }

                    Spacer(Modifier.width(4.dp))

                    OutlinedButton(
                        onClick = { onRotateYaw(-30f) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.RotateLeft, contentDescription = "Rotate left", modifier = Modifier.size(16.dp))
                    }
                    OutlinedButton(
                        onClick = { onRotateYaw(30f) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.RotateRight, contentDescription = "Rotate right", modifier = Modifier.size(16.dp))
                    }
                    OutlinedButton(
                        onClick = { onNudgeDepth(0.20f) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Closer")
                    }
                    OutlinedButton(
                        onClick = { onNudgeDepth(-0.20f) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Back")
                    }

                    Spacer(Modifier.weight(1f))

                    FilledTonalButton(
                        onClick = onResetPose,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.CenterFocusStrong, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Reset")
                    }
                }

                Spacer(Modifier.height(6.dp))

                // Hand gesture guidance & status footer
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.FrontHand,
                            contentDescription = null,
                            tint = if (handStatus.trackingConfigured) MaterialTheme.colorScheme.primary else Color(0xFFFFB74D),
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (handStatus.trackingConfigured) {
                                "${handStatus.activeMode}  •  1-hand pinch: Move  •  2-hand pinch: Rotate & Scale  •  Walk around in 6DoF"
                            } else {
                                "Walk around in 6DoF, use Gamepad sticks, or enable Hand Tracking for 2-hand pinch gestures"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (!hasHandPermission) {
                        OutlinedButton(
                            onClick = onRequestHandPermission,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("Enable Hands", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveStatusChip(connectionState: ConnectionState, banner: String?) {
    val dotColor = when (connectionState) {
        ConnectionState.CONNECTED -> Color(0xFF4CAF50)
        ConnectionState.CONNECTING -> Color(0xFFFFB74D)
        ConnectionState.DISCONNECTED -> Color(0xFF90A4AE)
    }
    val text = banner ?: when (connectionState) {
        ConnectionState.CONNECTED -> "Hot-Reload Live"
        ConnectionState.CONNECTING -> "Reconnecting..."
        ConnectionState.DISCONNECTED -> "Offline Cache"
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(Modifier.width(6.dp))
            Text(text = text, style = MaterialTheme.typography.labelSmall)
        }
    }
}
