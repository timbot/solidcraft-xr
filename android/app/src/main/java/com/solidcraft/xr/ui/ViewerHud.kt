package com.solidcraft.xr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.VerticalAlignBottom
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
import com.solidcraft.xr.xr.FloorPlantStatus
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
    onToggleFloorPlant: () -> Unit,
    onToggleLock: () -> Unit,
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
                                if (event.changes.none { it.pressed }) {
                                    // Stay true while hovered; Exit clears suppression.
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
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top bar: Projects + Model name & metrics + Status & actions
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
                            text = meta?.name ?: "Loading...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = buildString {
                            meta?.bboxMm?.let { append(it.formatDimensions()) }
                            if (isNotEmpty()) append(" • ")
                            append(
                                if (transformState.isOneToOne) "1:1"
                                else "%.2f×".format(transformState.scale)
                            )
                            if (transformState.isPlantedOnFloor) append(" • Floor")
                            if (transformState.isLocked) append(" • Locked")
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
                    if (!hasHandPermission) {
                        OutlinedButton(
                            onClick = onRequestHandPermission,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Hands", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    LiveStatusChip(
                        connectionState = connectionState,
                        banner = statusBanner ?: transformState.floorMessage ?: handStatus.activeMode.takeIf { it == "Locked" },
                    )
                    if (connectionState == ConnectionState.CONNECTED) {
                        IconButton(onClick = onForceReload) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload")
                        }
                    }
                    IconButton(onClick = { compact = !compact }) {
                        Icon(
                            if (compact) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                            contentDescription = if (compact) "Expand" else "Collapse",
                        )
                    }
                }
            }

            if (!compact) {
                Spacer(Modifier.height(6.dp))

                // Controls row: Scale + Floor + Lock + Rotate + Depth + Reset
                val btnPad = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                val iconBtnPad = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val is1to1 = transformState.isOneToOne
                    Button(
                        onClick = onScaleOneToOne,
                        contentPadding = btnPad,
                        colors = if (is1to1) {
                            ButtonDefaults.buttonColors()
                        } else {
                            ButtonDefaults.filledTonalButtonColors()
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.Straighten, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("1:1", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(
                        onClick = onScaleFit,
                        contentPadding = btnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Fit", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = { onScaleStep(0.8f) },
                        contentPadding = iconBtnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.Remove, contentDescription = "Scale down", modifier = Modifier.size(16.dp))
                    }
                    OutlinedButton(
                        onClick = { onScaleStep(1.25f) },
                        contentPadding = iconBtnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Scale up", modifier = Modifier.size(16.dp))
                    }

                    // Plant on Floor toggle
                    when (transformState.floorStatus) {
                        FloorPlantStatus.PLANTED -> {
                            Button(
                                onClick = onToggleFloorPlant,
                                contentPadding = btnPad,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Icon(Icons.Default.OpenWith, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Unplant", maxLines = 1, softWrap = false)
                            }
                        }
                        FloorPlantStatus.SCANNING -> {
                            OutlinedButton(
                                onClick = onToggleFloorPlant,
                                contentPadding = btnPad,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(5.dp))
                                Text("Floor...", maxLines = 1, softWrap = false)
                            }
                        }
                        FloorPlantStatus.FLOATING, FloorPlantStatus.UNAVAILABLE -> {
                            FilledTonalButton(
                                onClick = onToggleFloorPlant,
                                contentPadding = btnPad,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Icon(Icons.Default.VerticalAlignBottom, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Floor", maxLines = 1, softWrap = false)
                            }
                        }
                    }

                    // Lock position toggle
                    if (transformState.isLocked) {
                        Button(
                            onClick = onToggleLock,
                            contentPadding = btnPad,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary,
                            ),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Locked", maxLines = 1, softWrap = false)
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onToggleLock,
                            contentPadding = btnPad,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.LockOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Lock", maxLines = 1, softWrap = false)
                        }
                    }

                    OutlinedButton(
                        onClick = { onRotateYaw(-30f) },
                        contentPadding = iconBtnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.RotateLeft, contentDescription = "Rotate left", modifier = Modifier.size(16.dp))
                    }
                    OutlinedButton(
                        onClick = { onRotateYaw(30f) },
                        contentPadding = iconBtnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.RotateRight, contentDescription = "Rotate right", modifier = Modifier.size(16.dp))
                    }
                    OutlinedButton(
                        onClick = { onNudgeDepth(0.20f) },
                        contentPadding = btnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Closer", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = { onNudgeDepth(-0.20f) },
                        contentPadding = btnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Back", maxLines = 1, softWrap = false)
                    }

                    Spacer(Modifier.weight(1f))

                    FilledTonalButton(
                        onClick = onResetPose,
                        contentPadding = btnPad,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.CenterFocusStrong, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Reset", maxLines = 1, softWrap = false)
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
        ConnectionState.CONNECTED -> "Live"
        ConnectionState.CONNECTING -> "Connecting"
        ConnectionState.DISCONNECTED -> "Offline"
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
