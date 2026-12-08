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
import androidx.xr.runtime.HandTrackingMode
import androidx.xr.runtime.PlaneTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionConfigureSuccess
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.scene
import com.solidcraft.xr.data.BridgeClient
import com.solidcraft.xr.data.BridgeDiscovery
import com.solidcraft.xr.data.BridgeEvent
import com.solidcraft.xr.data.BridgeServer
import com.solidcraft.xr.data.ConnectionState
import com.solidcraft.xr.data.ExportMeta
import com.solidcraft.xr.data.LoadedModel
import com.solidcraft.xr.data.ServerPrefs
import com.solidcraft.xr.data.SolidCraftProject
import com.solidcraft.xr.ui.HomeBrowserScreen
import com.solidcraft.xr.ui.SolidCraftXrTheme
import com.solidcraft.xr.ui.ViewerHud
import com.solidcraft.xr.xr.DualHandGestureController
import com.solidcraft.xr.xr.FloorPlantStatus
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
    private var hasScenePermission by mutableStateOf(false)
    private var pendingPlantAfterPermission by mutableStateOf(false)
    private var requestReturnHomeCallback: (() -> Unit)? = null
    private var modelLoadJob: Job? = null

    private val handPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasHandPermission = granted
    }

    private val scenePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasScenePermission = granted
        if (!granted) {
            pendingPlantAfterPermission = false
        }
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

        hasHandPermission = hasPermission(PERMISSION_HAND_TRACKING)
        hasScenePermission = hasPermission(PERMISSION_SCENE_UNDERSTANDING)
        bridgeDiscovery.start()

        setContent {
            SolidCraftXrTheme {
                SolidCraftXrApp()
            }
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requestHandTrackingPermission() {
        if (!hasPermission(PERMISSION_HAND_TRACKING)) {
            handPermissionLauncher.launch(PERMISSION_HAND_TRACKING)
        } else {
            hasHandPermission = true
        }
    }

    private fun requestSceneUnderstandingPermission() {
        if (!hasPermission(PERMISSION_SCENE_UNDERSTANDING)) {
            scenePermissionLauncher.launch(PERMISSION_SCENE_UNDERSTANDING)
        } else {
            hasScenePermission = true
        }
    }

    /**
     * Configures both Hand Tracking and Plane Tracking together on the XR Session so enabling
     * one never resets the other. Gracefully degrades if plane tracking isn't supported.
     */
    private fun configureXrSession(
        session: Session,
        wantHands: Boolean,
        wantPlanes: Boolean,
    ): Pair<Boolean, Boolean> {
        val desiredHands = if (wantHands) HandTrackingMode.BOTH else HandTrackingMode.DISABLED
        val desiredPlanes = if (wantPlanes) PlaneTrackingMode.HORIZONTAL_AND_VERTICAL else PlaneTrackingMode.DISABLED

        val combinedOk = runCatching {
            val res = session.configure(
                session.config.copy(
                    handTracking = desiredHands,
                    planeTracking = desiredPlanes,
                )
            )
            res is SessionConfigureSuccess
        }.getOrDefault(false)

        if (combinedOk) {
            return wantHands to wantPlanes
        }

        // If combined config failed (e.g., device does not support horizontal plane tracking),
        // fall back to enabling hand tracking alone so gestures keep working.
        if (wantHands && wantPlanes) {
            val handsOnlyOk = runCatching {
                val res = session.configure(
                    session.config.copy(
                        handTracking = HandTrackingMode.BOTH,
                        planeTracking = PlaneTrackingMode.DISABLED,
                    )
                )
                res is SessionConfigureSuccess
            }.getOrDefault(false)
            return handsOnlyOk to false
        }

        return false to false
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
        val cachedIds by bridgeClient.cachedProjectIds.collectAsState()
        val cacheSummary by bridgeClient.offlineCacheSummary.collectAsState()
        val transformState by modelViewer.transformState.collectAsState()
        val handStatus by handController.status.collectAsState()

        var savedServers by remember { mutableStateOf(serverPrefs.getSavedServers()) }
        var activeServer by remember { mutableStateOf(serverPrefs.getLastServer()) }
        var projects by remember { mutableStateOf(bridgeClient.getOfflineProjects()) }
        var isLoadingProjects by remember { mutableStateOf(false) }
        var browserStatus by remember { mutableStateOf<String?>(null) }

        var selectedProject by remember { mutableStateOf<SolidCraftProject?>(null) }
        var activeMeta by remember { mutableStateOf<ExportMeta?>(null) }
        var pendingLoadedModel by remember { mutableStateOf<LoadedModel?>(null) }
        var pendingPreservePose by remember { mutableStateOf(false) }
        var isLoadingModel by remember { mutableStateOf(false) }
        var viewerBanner by remember { mutableStateOf<String?>(null) }
        var planeTrackingActive by remember { mutableStateOf(false) }

        fun refreshProjects(server: BridgeServer? = activeServer) {
            scope.launch {
                val offlineList = bridgeClient.getOfflineProjects()
                if (server == null) {
                    projects = offlineList
                    browserStatus = if (offlineList.isNotEmpty()) "Offline • ${offlineList.size} cached" else null
                    return@launch
                }
                isLoadingProjects = true
                runCatching { bridgeClient.fetchProjects(server) }
                    .onSuccess { list ->
                        projects = list
                        browserStatus = null
                    }
                    .onFailure { err ->
                        Log.w(TAG, "Failed fetching projects from ${server.baseUrl}: ${err.message}")
                        projects = offlineList
                        browserStatus = if (offlineList.isNotEmpty()) {
                            "Offline • ${offlineList.size} cached"
                        } else {
                            "Bridge unreachable"
                        }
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
            pendingPlantAfterPermission = false
            isViewerMode = false
            selectedProject = null
            activeMeta = null
            pendingLoadedModel = null
            viewerBanner = null
            flyController.isLocked = false
            flyController.stop()
            handController.setSuppressed("user_lock", false)
            handController.stop()
            modelViewer.clear()
            bridgeClient.subscribeToProject(null)
            runCatching { session?.scene?.requestHomeSpace() }
            // Refresh offline badge state when returning to Home Space
            if (connectionState != ConnectionState.CONNECTED) {
                projects = bridgeClient.getOfflineProjects()
            }
        }

        fun toggleLockPosition() {
            val locked = modelViewer.toggleLocked()
            handController.setSuppressed("user_lock", locked)
            flyController.isLocked = locked
        }

        fun openProjectInViewer(project: SolidCraftProject, forceRefresh: Boolean = false) {
            selectedProject = project
            isViewerMode = true
            isLoadingModel = true
            val preferOffline = !forceRefresh &&
                (connectionState != ConnectionState.CONNECTED || project.source == "offline")
            viewerBanner = if (preferOffline) "Loading cached model..." else "Exporting GLB..."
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
                        preferOffline = preferOffline,
                    )
                }.onSuccess { loaded ->
                    if (!isViewerMode || selectedProject?.id != project.id) return@onSuccess
                    activeMeta = loaded.meta
                    pendingPreservePose = forceRefresh
                    pendingLoadedModel = loaded
                    isLoadingModel = false
                    viewerBanner = if (loaded.fromOfflineCache) "Offline Cache" else null
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    Log.e(TAG, "Failed loading project ${project.name}", err)
                    isLoadingModel = false
                    viewerBanner = "Load error: ${err.message}"
                }
            }
        }

        fun toggleFloorPlant() {
            val activeSession = session ?: return
            when (transformState.floorStatus) {
                FloorPlantStatus.PLANTED -> {
                    modelViewer.unplantFromFloor()
                    viewerBanner = null
                }
                FloorPlantStatus.SCANNING -> {
                    modelViewer.cancelFloorScan()
                    viewerBanner = null
                }
                FloorPlantStatus.FLOATING, FloorPlantStatus.UNAVAILABLE -> {
                    if (!hasScenePermission) {
                        pendingPlantAfterPermission = true
                        requestSceneUnderstandingPermission()
                        return
                    }
                    val (_, planesOk) = configureXrSession(
                        session = activeSession,
                        wantHands = hasHandPermission,
                        wantPlanes = true,
                    )
                    planeTrackingActive = planesOk
                    modelViewer.plantOnFloor(
                        scope = lifecycleScope,
                        session = activeSession,
                        planeTrackingEnabled = planesOk,
                        onStatusMessage = { msg -> viewerBanner = msg },
                    )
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
            } else if (activeServer != null && connectionState == ConnectionState.DISCONNECTED) {
                val match = discoveredServers.firstOrNull { it.name == activeServer?.name }
                if (match != null && match.host != activeServer?.host) {
                    selectServer(match)
                }
            }
        }

        // Initial connection to last remembered server (or offline cache if none)
        LaunchedEffect(Unit) {
            val srv = activeServer
            if (srv != null) {
                bridgeClient.connectLiveUpdates(lifecycleScope, srv)
                refreshProjects(srv)
            } else {
                refreshProjects(null)
            }
        }

        // Auto-refresh full project list whenever bridge reconnects after being offline
        LaunchedEffect(connectionState) {
            if (connectionState == ConnectionState.CONNECTED && !isViewerMode) {
                refreshProjects()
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
                    if (viewerBanner?.startsWith("3D load error") == true ||
                        viewerBanner == "Loading cached model..." ||
                        viewerBanner == "Exporting GLB..."
                    ) {
                        viewerBanner = if (loaded.fromOfflineCache) "Offline Cache" else null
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

        // Configure XR session tracking (hands + planes) & start gesture/fly controllers in Full Space
        LaunchedEffect(isViewerMode, session, isSpatial3dReady, hasHandPermission, hasScenePermission) {
            val activeSession = session
            if (isViewerMode && activeSession != null && isSpatial3dReady) {
                val (handsOk, planesOk) = configureXrSession(
                    session = activeSession,
                    wantHands = hasHandPermission,
                    wantPlanes = hasScenePermission,
                )
                planeTrackingActive = planesOk
                flyController.start(lifecycleScope)
                if (handsOk) {
                    handController.start(lifecycleScope, activeSession, handTrackingEnabled = true)
                } else {
                    handController.stop()
                }

                // If user just granted spatial permission after tapping "Floor", plant immediately!
                if (pendingPlantAfterPermission && hasScenePermission) {
                    pendingPlantAfterPermission = false
                    modelViewer.plantOnFloor(
                        scope = lifecycleScope,
                        session = activeSession,
                        planeTrackingEnabled = planesOk,
                        onStatusMessage = { msg -> viewerBanner = msg },
                    )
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
                        .width(1020.dp)
                        .height(132.dp)
                        .offset(x = 0.dp, y = (-440).dp, z = 480.dp)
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
                        onToggleFloorPlant = { toggleFloorPlant() },
                        onToggleLock = { toggleLockPosition() },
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
            ViewerHud(
                meta = activeMeta,
                isLoadingModel = isLoadingModel,
                statusBanner = viewerBanner ?: "Opening...",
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
                onToggleFloorPlant = { toggleFloorPlant() },
                onToggleLock = { toggleLockPosition() },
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
                cachedIds = cachedIds,
                cacheSummary = cacheSummary,
                isLoading = isLoadingProjects,
                statusMessage = browserStatus,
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
                onClearCache = {
                    bridgeClient.clearOfflineCache()
                    refreshProjects()
                },
            )
        }
    }

    companion object {
        private const val TAG = "SolidCraftXR"
        private const val PERMISSION_HAND_TRACKING = "android.permission.HAND_TRACKING"
        private const val PERMISSION_SCENE_UNDERSTANDING = "android.permission.SCENE_UNDERSTANDING_COARSE"
    }
}
