package com.solidcraft.xr.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.solidcraft.xr.data.BridgeClient
import com.solidcraft.xr.data.BridgeServer
import com.solidcraft.xr.data.ConnectionState
import com.solidcraft.xr.data.OfflineCacheSummary
import com.solidcraft.xr.data.SolidCraftProject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeBrowserScreen(
    activeServer: BridgeServer?,
    discoveredServers: List<BridgeServer>,
    savedServers: List<BridgeServer>,
    connectionState: ConnectionState,
    projects: List<SolidCraftProject>,
    cachedIds: Set<String>,
    cacheSummary: OfflineCacheSummary,
    isLoading: Boolean,
    statusMessage: String?,
    bridgeClient: BridgeClient,
    onSelectServer: (BridgeServer) -> Unit,
    onConnectManual: (host: String, port: Int) -> Unit,
    onRefresh: () -> Unit,
    onOpenProject: (SolidCraftProject) -> Unit,
    onClearCache: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var filterMode by remember { mutableStateOf("all") } // "all", "recent", "offline"
    var showServerDialog by remember { mutableStateOf(false) }

    val isOffline = connectionState != ConnectionState.CONNECTED

    val projectsWithCacheState = remember(projects, cachedIds) {
        projects.map { p ->
            val cached = p.isAvailableOffline || p.id in cachedIds
            if (cached == p.isAvailableOffline) p else p.copy(isAvailableOffline = cached)
        }
    }

    val cachedCount = remember(projectsWithCacheState) {
        projectsWithCacheState.count { it.isAvailableOffline }
    }

    val filtered = remember(projectsWithCacheState, searchQuery, filterMode) {
        projectsWithCacheState.filter { p ->
            val matchesFilter = when (filterMode) {
                "recent" -> p.source == "recent"
                "offline" -> p.isAvailableOffline
                else -> true
            }
            val q = searchQuery.trim().lowercase()
            val matchesSearch = q.isEmpty() ||
                p.name.lowercase().contains(q) ||
                p.folder.lowercase().contains(q)
            matchesFilter && matchesSearch
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
            // Header row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.ViewInAr,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(32.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "SolidCraft XR",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ServerStatusPill(
                        server = activeServer,
                        connectionState = connectionState,
                        discoveredCount = discoveredServers.size,
                        cachedCount = cacheSummary.modelCount,
                        onClick = { showServerDialog = true },
                    )
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh projects")
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // Search & filter bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search .sc designs...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                )
                FilterChip(
                    selected = filterMode == "all",
                    onClick = { filterMode = "all" },
                    label = { Text("All (${projectsWithCacheState.size})") },
                )
                FilterChip(
                    selected = filterMode == "recent",
                    onClick = { filterMode = "recent" },
                    label = { Text("Recent") },
                )
                FilterChip(
                    selected = filterMode == "offline",
                    onClick = { filterMode = "offline" },
                    label = { Text("Cached ($cachedCount)") },
                )
            }

            if (statusMessage != null) {
                Spacer(Modifier.height(10.dp))
                val bannerColor = if (isOffline && cacheSummary.modelCount > 0) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
                val contentColor = if (isOffline && cacheSummary.modelCount > 0) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
                Surface(
                    color = bannerColor,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.Default.CloudOff,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = statusMessage,
                                color = contentColor,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        TextButton(onClick = onRefresh) {
                            Text("Retry")
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // Project grid
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isLoading && projectsWithCacheState.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(12.dp))
                            Text("Discovering SolidCraft designs...")
                        }
                    }
                    filtered.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                Icons.Default.Computer,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = when {
                                    filterMode == "offline" -> "No cached models"
                                    activeServer == null -> "No bridge connected"
                                    isOffline -> "Offline"
                                    else -> "No matching designs"
                                },
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.height(14.dp))
                            Button(onClick = { showServerDialog = true }) {
                                Text("Bridge & Cache")
                            }
                        }
                    }
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = 240.dp),
                            contentPadding = PaddingValues(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(filtered, key = { it.id }) { project ->
                                ProjectCard(
                                    project = project,
                                    activeServer = activeServer,
                                    preferCacheOnly = isOffline,
                                    bridgeClient = bridgeClient,
                                    onClick = { onOpenProject(project) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showServerDialog) {
        ServerPickerDialog(
            activeServer = activeServer,
            discoveredServers = discoveredServers,
            savedServers = savedServers,
            cacheSummary = cacheSummary,
            onDismiss = { showServerDialog = false },
            onSelectServer = {
                onSelectServer(it)
                showServerDialog = false
            },
            onConnectManual = { host, port ->
                onConnectManual(host, port)
                showServerDialog = false
            },
            onClearCache = {
                onClearCache()
            },
        )
    }
}

@Composable
private fun ServerStatusPill(
    server: BridgeServer?,
    connectionState: ConnectionState,
    discoveredCount: Int,
    cachedCount: Int,
    onClick: () -> Unit,
) {
    val dotColor = when (connectionState) {
        ConnectionState.CONNECTED -> Color(0xFF4CAF50)
        ConnectionState.CONNECTING -> Color(0xFFFFB74D)
        ConnectionState.DISCONNECTED -> Color(0xFF90A4AE)
    }
    val label = when {
        server != null && connectionState == ConnectionState.CONNECTED -> "${server.name} • Live"
        server != null && connectionState == ConnectionState.CONNECTING -> "${server.name} • Connecting"
        cachedCount > 0 -> "Offline • $cachedCount cached"
        server != null -> "${server.name} • Offline"
        discoveredCount > 0 -> "$discoveredCount Mac(s) found"
        else -> "Connect Bridge"
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick)
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(24.dp)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(Modifier.width(8.dp))
            Text(text = label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun ProjectCard(
    project: SolidCraftProject,
    activeServer: BridgeServer?,
    preferCacheOnly: Boolean,
    bridgeClient: BridgeClient,
    onClick: () -> Unit,
) {
    var thumb by remember(project.id, activeServer?.key, preferCacheOnly) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(project.id, activeServer?.key, preferCacheOnly) {
        if (project.hasThumbnail || project.isAvailableOffline) {
            val bytes = bridgeClient.fetchThumbnailBytes(
                server = activeServer,
                projectId = project.id,
                preferCacheOnly = preferCacheOnly,
            )
            if (bytes != null) {
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) {
                    thumb = bmp.asImageBitmap()
                }
            }
        }
    }

    Card(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(16.dp)),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .background(Color(0xFF0E1620)),
                contentAlignment = Alignment.Center,
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb!!,
                        contentDescription = project.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.ViewInAr,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                        modifier = Modifier.size(44.dp),
                    )
                }

                // Badges
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (project.source == "recent") {
                        BadgeChip("Recent", MaterialTheme.colorScheme.primaryContainer)
                    }
                    if (project.isAvailableOffline) {
                        BadgeChip("Cached", Color(0xFF1B5E20))
                    }
                }
            }

            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = project.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = project.folder,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val infoText = project.cachedBboxMm?.formatDimensions()
                        ?: formatBytes(project.sizeBytes)
                    Text(
                        text = infoText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = formatDate(project.modifiedMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun BadgeChip(text: String, bg: Color) {
    Surface(color = bg.copy(alpha = 0.9f), shape = RoundedCornerShape(8.dp)) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun ServerPickerDialog(
    activeServer: BridgeServer?,
    discoveredServers: List<BridgeServer>,
    savedServers: List<BridgeServer>,
    cacheSummary: OfflineCacheSummary,
    onDismiss: () -> Unit,
    onSelectServer: (BridgeServer) -> Unit,
    onConnectManual: (String, Int) -> Unit,
    onClearCache: () -> Unit,
) {
    var manualHost by remember { mutableStateOf(activeServer?.host ?: "") }
    var manualPort by remember { mutableStateOf((activeServer?.port ?: 8765).toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("SolidCraft XR Bridge & Cache") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (discoveredServers.isNotEmpty()) {
                    Text(
                        "Discovered on Wi-Fi (Bonjour)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    discoveredServers.forEach { srv ->
                        OutlinedButton(
                            onClick = { onSelectServer(srv) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("${srv.name} (${srv.host}:${srv.port})")
                        }
                    }
                } else {
                    Text(
                        "Scanning local Wi-Fi for _solidcraft-xr._tcp...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val extraSaved = savedServers.filter { s ->
                    discoveredServers.none { it.host == s.host && it.port == s.port }
                }
                if (extraSaved.isNotEmpty()) {
                    Text(
                        "Recent Servers",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    extraSaved.take(3).forEach { srv ->
                        OutlinedButton(
                            onClick = { onSelectServer(srv) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.CloudDone, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("${srv.name} (${srv.host}:${srv.port})")
                        }
                    }
                }

                Text(
                    "Connect by IP or Hostname",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it },
                        label = { Text("Host / IP") },
                        placeholder = { Text("my-mac.local or IP") },
                        singleLine = true,
                        modifier = Modifier.weight(2f),
                    )
                    OutlinedTextField(
                        value = manualPort,
                        onValueChange = { manualPort = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Offline Model Cache",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (cacheSummary.modelCount == 0) {
                                "No models cached yet"
                            } else {
                                "${cacheSummary.modelCount} model(s) • ${formatBytes(cacheSummary.totalBytes)}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (cacheSummary.modelCount > 0) {
                        TextButton(onClick = onClearCache) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Clear")
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val h = manualHost.trim()
                    val p = manualPort.toIntOrNull() ?: 8765
                    if (h.isNotEmpty()) onConnectManual(h, p)
                }
            ) {
                Text("Connect")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576 -> "%.1f MB".format(bytes / 1_048_576f)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024f)
    else -> "$bytes B"
}

private fun formatDate(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(ms))
}
