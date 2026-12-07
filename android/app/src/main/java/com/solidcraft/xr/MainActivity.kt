package com.solidcraft.xr

import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.xr.compose.platform.LocalSession
import androidx.xr.compose.platform.LocalSpatialCapabilities
import androidx.xr.compose.spatial.Subspace
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.layout.MovePolicy
import androidx.xr.compose.subspace.layout.SpatialMoveEventType
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.height
import androidx.xr.compose.subspace.layout.movable
import androidx.xr.compose.subspace.layout.offset
import androidx.xr.compose.subspace.layout.width
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.scene
import com.solidcraft.xr.data.BridgeClient
import com.solidcraft.xr.data.BridgeDiscovery
import com.solidcraft.xr.data.BridgeEvent
import com.solidcraft.xr.data.BridgeServer
import com.solidcraft.xr.data.ExportMeta
import com.solidcraft.xr.data.LoadedModel
import com.solidcraft.xr.data.ServerPrefs
import com.solidcraft.xr.data.SolidCraftProject
import com.solidcraft.xr.ui.HomeBrowserScreen
import com.solidcraft.xr.ui.SolidCraftXrTheme
import com.solidcraft.xr.ui.ViewerHud
import com.solidcraft.xr.xr.DualHandGestureController
import com.solidcraft.xr.xr.FlyInputController
import com.solidcraft.xr.xr.ModelViewerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var serverPrefs: ServerPrefs
    private lateinit var bridgeDiscovery: BridgeDiscovery
    private lateinit var bridgeClient: BridgeClient
    private lateinit var modelViewer: ModelViewerController
    private lateinit var handController: DualHandGestureController
    private lateinit var flyController: FlyInputController

    private var isViewerMode by mutableStateOf(false)
    private var hasHandPermission by mutableStateOf(false)
    private var requestReturnHomeCallback: (() -> Unit)? = null
    private var modelLoadJob: Job? = null

    private val handPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasHandPermission = granted
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        serverPrefs = ServerPrefs(this)
        bridgeDiscovery = BridgeDiscovery(this)
        bridgeClient = BridgeClient(this)
        modelViewer = ModelViewerController()
        handController = DualHandGestureController(modelViewer)
        flyController = FlyInputController(
            viewerController = modelViewer,
            onToggleOneToOne = {
                if (modelViewer.transformState.value.isOneToOne) {
                    modelViewer.setScaleFit()
                } else {
                    modelViewer.setScaleOneToOne()
                }
            },
            onReturnHome = { requestReturnHomeCallback?.invoke() },
        )

        hasHandPermission = checkHandPermission()
        bridgeDiscovery.start()

        setContent {
            SolidCraftXrTheme {
                SolidCraftXrApp()
            }
        }
    }

    private fun checkHandPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, PERMISSION_HAND_TRACKING) == PackageManager.PERMISSION_GRANTED

    private fun requestHandTrackingPermission() {
        if (!checkHandPermission()) {
            handPermissionLauncher.launch(PERMISSION_HAND_TRACKING)
        } else {
            hasHandPermission = true
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (isViewerMode && flyController.onGenericMotionEvent(event)) {
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isViewerMode && flyController.onKeyDown(keyCode, event)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isViewerMode && flyController.onKeyUp(keyCode)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        modelLoadJob?.cancel()
        flyController.stop()
        handController.stop()
        modelViewer.clear()
        bridgeDiscovery.stop()
        bridgeClient.close()
    }

    @Composable
    private fun SolidCraftXrApp() {
        val scope = rememberCoroutineScope()
        val session: Session? = LocalSession.current
        val spatialCapabilities = LocalSpatialCapabilities.current

        val discoveredServers by bridgeDiscovery.discoveredServers.collectAsState()
        val connectionState by bridgeClient.connectionState.collectAsState()
        val transformState by modelViewer.transformState.collectAsState()
        val handStatus by handController.status.collectAsState()

        var savedServers by remember { mutableStateOf(serverPrefs.getSavedServers()) }
        var activeServer by remember { mutableStateOf(serverPrefs.getLastServer()) }
        var projects by remember { mutableStateOf(bridgeClient.getOfflineProjects()) }
        var isLoadingProjects by remember { mutableStateOf(false) }
        var browserError by remember { mutableStateOf<String?>(null) }

        var selectedProject by remember { mutableStateOf<SolidCraftProject?>(null) }
        var activeMeta by remember { mutableStateOf<ExportMeta?>(null) }
        var pendingLoadedModel by remember { mutableStateOf<LoadedModel?>(null) }
        var pendingPreservePose by remember { mutableStateOf(false) }
        var isLoadingModel by remember { mutableStateOf(false) }
        var viewerBanner by remember { mutableStateOf<String?>(null) }

        fun refreshProjects(server: BridgeServer? = activeServer) {
            scope.launch {
                if (server == null) {
                    projects = bridgeClient.getOfflineProjects()
                    return@launch
                }
                isLoadingProjects = true
                browserError = null
                runCatching { bridgeClient.fetchProjects(server) }
                    .onSuccess { list ->
                        projects = list
                    }
                    .onFailure { err ->
                        Log.w(TAG, "Failed fetching projects from ${server.baseUrl}: ${err.message}")
                        browserError = "Could not reach ${server.host}:${server.port} — showing cached models"
                        projects = bridgeClient.getOfflineProjects()
                    }
                isLoadingProjects = false
            }
        }

        fun selectServer(server: BridgeServer) {
            activeServer = server
            serverPrefs.saveLastServer(server)
            savedServers = serverPrefs.getSavedServers()
            bridgeClient.connectLiveUpdates(lifecycleScope, server)
            refreshProjects(server)
        }

        fun exitViewerToHome() {
            modelLoadJob?.cancel()
            modelLoadJob = null
            isViewerMode = false
            selectedProject = null
            activeMeta = null
            pendingLoadedModel = null
            viewerBanner = null
            flyController.stop()
            handController.stop()
            modelViewer.clear()
            bridgeClient.subscribeToProject(null)
            runCatching { session?.scene?.requestHomeSpace() }
        }

        fun openProjectInViewer(project: SolidCraftProject, forceRefresh: Boolean = false) {
            selectedProject = project
            isViewerMode = true
            isLoadingModel = true
            viewerBanner = "Exporting GLB..."
            bridgeClient.subscribeToProject(project.id)

            // Transition to Full Space for 3D SceneCore viewing
            runCatching { session?.scene?.requestFullSpace() }

            if (!hasHandPermission) {
                requestHandTrackingPermission()
            }

            lifecycleScope.launch {
                runCatching {
                    bridgeClient.loadModel(
                        server = activeServer,
                        projectId = project.id,
                        forceRefresh = forceRefresh,
                    )
                }.onSuccess { loaded ->
                    if (!isViewerMode || selectedProject?.id != project.id) return@onSuccess
                    activeMeta = loaded.meta
                    pendingPreservePose = forceRefresh
                    pendingLoadedModel = loaded
                    isLoadingModel = false
                    viewerBanner = if (loaded.fromOfflineCache) "Loaded from Aura cache" else null
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    Log.e(TAG, "Failed loading project ${project.name}", err)
                    isLoadingModel = false
                    viewerBanner = "Load error: ${err.message}"
                }
            }
        }

        DisposableEffect(Unit) {
            requestReturnHomeCallback = { exitViewerToHome() }
            onDispose { requestReturnHomeCallback = null }
        }

        // Auto-select the first Bonjour-discovered Mac bridge if we don't have an active server yet
        LaunchedEffect(discoveredServers) {
            if (activeServer == null && discoveredServers.isNotEmpty()) {
                selectServer(discoveredServers.first())
            } else if (activeServer != null && connectionState == com.solidcraft.xr.data.ConnectionState.DISCONNECTED) {
                // Only update IP if currently disconnected (prevents bouncing on multi-homed Macs)
                val match = discoveredServers.firstOrNull { it.name == activeServer?.name }
                if (match != null && match.host != activeServer?.host) {
                    selectServer(match)
                }
            }
        }

        // Initial connection to last remembered server
        LaunchedEffect(Unit) {
            activeServer?.let { srv ->
                bridgeClient.connectLiveUpdates(lifecycleScope, srv)
                refreshProjects(srv)
            }
        }

        // Live WebSocket hot-reload events
        LaunchedEffect(Unit) {
            bridgeClient.events.collect { event ->
                when (event) {
                    is BridgeEvent.ProjectsChanged -> {
                        if (!isViewerMode) {
                            refreshProjects()
                        }
                    }
                    is BridgeEvent.ModelUpdated -> {
                        val current = selectedProject
                        val srv = activeServer
                        if (isViewerMode && current != null && current.id == event.projectId && srv != null) {
                            isLoadingModel = true
                            viewerBanner = "Hot-reloading..."
                            runCatching {
                                bridgeClient.downloadOrUseCachedGlb(srv, event.meta)
                            }.onSuccess { loaded ->
                                activeMeta = loaded.meta
                                pendingPreservePose = true
                                pendingLoadedModel = loaded
                                isLoadingModel = false
                                viewerBanner = "Reloaded (${event.meta.exportMs} ms)"
                                scope.launch {
                                    delay(3000)
                                    if (viewerBanner?.startsWith("Reloaded") == true) {
                                        viewerBanner = null
                                    }
                                }
                            }.onFailure { err ->
                                isLoadingModel = false
                                viewerBanner = "Reload failed: ${err.message}"
                            }
                        }
                    }
                    is BridgeEvent.ExportError -> {
                        if (isViewerMode && selectedProject?.id == event.projectId) {
                            viewerBanner = "SolidCraft export error"
                        }
                    }
                }
            }
        }

        // Load or hot-swap the GltfModelEntity once Full Space spatial content is active.
        // Launched on lifecycleScope so clearing pendingLoadedModel does NOT cancel the load!
        val isSpatial3dReady = spatialCapabilities.isContent3dEnabled || spatialCapabilities.isSpatialUiEnabled
        LaunchedEffect(pendingLoadedModel, session, isViewerMode, isSpatial3dReady) {
            val loaded = pendingLoadedModel ?: return@LaunchedEffect
            val activeSession = session ?: return@LaunchedEffect
            if (!isViewerMode || !isSpatial3dReady) return@LaunchedEffect

            val preserve = pendingPreservePose
            pendingLoadedModel = null
            modelLoadJob?.cancel()
            modelLoadJob = lifecycleScope.launch {
                try {
                    isLoadingModel = true
                    modelViewer.loadOrSwapModel(activeSession, loaded, preservePose = preserve)
                    isLoadingModel = false
                    if (viewerBanner?.startsWith("3D load error") == true) {
                        viewerBanner = null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    Log.e(TAG, "SceneCore GltfModel load failed", err)
                    isLoadingModel = false
                    viewerBanner = "3D load error: ${err.message}"
                }
            }
        }

        // Start/stop dual-hand gestures & gamepad fly controls while in Full Space viewer mode
        LaunchedEffect(isViewerMode, session, isSpatial3dReady, hasHandPermission) {
            val activeSession = session
            if (isViewerMode && activeSession != null && isSpatial3dReady) {
                flyController.start(lifecycleScope)
                if (hasHandPermission) {
                    handController.start(lifecycleScope, activeSession)
                }
            } else {
                flyController.stop()
                handController.stop()
            }
        }

        // Render UI: Home Space 2D Project Browser vs. Full Space floating HUD
        if (isViewerMode && isSpatial3dReady) {
            Subspace {
                SpatialPanel(
                    modifier = SubspaceModifier
                        .width(860.dp)
                        .height(170.dp)
                        .offset(x = 0.dp, y = (-340).dp, z = 120.dp)
                        .movable(
                            enabled = true,
                            movePolicy = MovePolicy.system(
                                scaleWithDistance = false,
                                onMove = { event ->
                                    when (event.type) {
                                        SpatialMoveEventType.Start,
                                        SpatialMoveEventType.Moving ->
                                            handController.setSuppressed("panel_move", true)
                                        SpatialMoveEventType.End ->
                                            handController.setSuppressed("panel_move", false)
                                    }
                                },
                            ),
                        )
                ) {
                    ViewerHud(
                        meta = activeMeta,
                        isLoadingModel = isLoadingModel,
                        statusBanner = viewerBanner,
                        connectionState = connectionState,
                        transformState = transformState,
                        handStatus = handStatus,
                        hasHandPermission = hasHandPermission,
                        onRequestHandPermission = { requestHandTrackingPermission() },
                        onScaleOneToOne = { modelViewer.setScaleOneToOne() },
                        onScaleFit = { modelViewer.setScaleFit() },
                        onScaleStep = { factor -> modelViewer.scaleBy(factor) },
                        onRotateYaw = { deg -> modelViewer.orbitYawPitch(deg, 0f) },
                        onNudgeDepth = { dz -> modelViewer.translateBy(Vector3(0f, 0f, dz)) },
                        onResetPose = { modelViewer.resetPose() },
                        onForceReload = {
                            selectedProject?.let { openProjectInViewer(it, forceRefresh = true) }
                        },
                        onBackToHome = { exitViewerToHome() },
                        onHudPointerActive = { active ->
                            handController.setSuppressed("hud_pointer", active)
                        },
                    )
                }
            }
        } else if (isViewerMode) {
            // Brief fallback panel while transitioning into Full Space (or on non-XR devices)
            ViewerHud(
                meta = activeMeta,
                isLoadingModel = isLoadingModel,
                statusBanner = viewerBanner ?: "Entering Full Space...",
                connectionState = connectionState,
                transformState = transformState,
                handStatus = handStatus,
                hasHandPermission = hasHandPermission,
                onRequestHandPermission = { requestHandTrackingPermission() },
                onScaleOneToOne = { modelViewer.setScaleOneToOne() },
                onScaleFit = { modelViewer.setScaleFit() },
                onScaleStep = { factor -> modelViewer.scaleBy(factor) },
                onRotateYaw = { deg -> modelViewer.orbitYawPitch(deg, 0f) },
                onNudgeDepth = { dz -> modelViewer.translateBy(Vector3(0f, 0f, dz)) },
                onResetPose = { modelViewer.resetPose() },
                onForceReload = {
                    selectedProject?.let { openProjectInViewer(it, forceRefresh = true) }
                },
                onBackToHome = { exitViewerToHome() },
            )
        } else {
            HomeBrowserScreen(
                activeServer = activeServer,
                discoveredServers = discoveredServers,
                savedServers = savedServers,
                connectionState = connectionState,
                projects = projects,
                isLoading = isLoadingProjects,
                errorMessage = browserError,
                bridgeClient = bridgeClient,
                onSelectServer = { selectServer(it) },
                onConnectManual = { host, port ->
                    scope.launch {
                        val candidate = BridgeServer(name = host, host = host, port = port, source = "manual")
                        val probed = bridgeClient.probeServer(candidate) ?: candidate
                        selectServer(probed)
                    }
                },
                onRefresh = { refreshProjects() },
                onOpenProject = { openProjectInViewer(it) },
            )
        }
    }

    companion object {
        private const val TAG = "SolidCraftXR"
        private const val PERMISSION_HAND_TRACKING = "android.permission.HAND_TRACKING"
    }
}
