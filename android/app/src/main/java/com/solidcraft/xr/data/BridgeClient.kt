package com.solidcraft.xr.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface BridgeEvent {
    data class ModelUpdated(val projectId: String, val meta: ExportMeta) : BridgeEvent
    data object ProjectsChanged : BridgeEvent
    data class ExportError(val projectId: String, val error: String) : BridgeEvent
}

data class OfflineCacheSummary(
    val modelCount: Int = 0,
    val totalBytes: Long = 0L,
)

class BridgeClient(context: Context) {
    private val cacheRoot = File(context.filesDir, "model_cache").apply { mkdirs() }
    private val glbCacheDir = File(cacheRoot, "glb").apply { mkdirs() }
    private val thumbCacheDir = File(cacheRoot, "thumbs").apply { mkdirs() }
    private val indexFile = File(cacheRoot, "offline_index.json")
    private val indexLock = Any()

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<BridgeEvent> = _events.asSharedFlow()

    private val _offlineCacheSummary = MutableStateFlow(computeCacheSummary())
    val offlineCacheSummary: StateFlow<OfflineCacheSummary> = _offlineCacheSummary.asStateFlow()

    private val _cachedProjectIds = MutableStateFlow(loadValidOfflineEntries().keys)
    val cachedProjectIds: StateFlow<Set<String>> = _cachedProjectIds.asStateFlow()

    private var activeWebSocket: WebSocket? = null
    private var wsReconnectJob: Job? = null
    private var currentWsServer: BridgeServer? = null
    private var subscribedProjectId: String? = null

    suspend fun probeServer(server: BridgeServer): BridgeServer? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("${server.baseUrl}/api/info").build()
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val json = JSONObject(body)
                val name = json.optString("name", server.name).ifBlank { server.host }
                server.copy(name = name)
            }
        }.getOrNull()
    }

    suspend fun fetchProjects(server: BridgeServer): List<SolidCraftProject> = withContext(Dispatchers.IO) {
        val offlineEntries = loadValidOfflineEntries()
        val req = Request.Builder().url("${server.baseUrl}/api/projects").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Bridge returned HTTP ${resp.code}")
            val json = JSONObject(resp.body?.string() ?: "{}")
            val arr = json.optJSONArray("projects") ?: JSONArray()
            val remoteIds = mutableSetOf<String>()
            val combined = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("id")
                    remoteIds.add(id)
                    val offlineEntry = offlineEntries[id]
                    add(
                        SolidCraftProject(
                            id = id,
                            name = o.getString("name"),
                            displayPath = o.optString("display_path", ""),
                            folder = o.optString("folder", ""),
                            modifiedMs = o.optLong("modified_ms", 0L),
                            sizeBytes = o.optLong("size_bytes", 0L),
                            source = o.optString("source", "scan"),
                            hasThumbnail = o.optBoolean("has_thumbnail", false) ||
                                File(thumbCacheDir, "$id.png").isFile,
                            cachedBodyCount = if (o.isNull("cached_body_count")) {
                                offlineEntry?.meta?.bodyCount
                            } else {
                                o.optInt("cached_body_count")
                            },
                            cachedBboxMm = parseBbox(o.optJSONObject("cached_bbox_mm"))
                                ?: offlineEntry?.meta?.bboxMm,
                            isAvailableOffline = offlineEntry != null,
                        )
                    )
                }

                // Preserve any cached models that aren't currently present on this bridge
                for ((id, entry) in offlineEntries) {
                    if (id !in remoteIds) {
                        val glb = File(glbCacheDir, entry.glbFileName)
                        add(
                            SolidCraftProject(
                                id = entry.meta.id,
                                name = entry.meta.name,
                                displayPath = entry.meta.displayPath,
                                folder = "Cached on device",
                                modifiedMs = glb.lastModified(),
                                sizeBytes = glb.length(),
                                source = "offline",
                                hasThumbnail = File(thumbCacheDir, "$id.png").isFile,
                                cachedBodyCount = entry.meta.bodyCount,
                                cachedBboxMm = entry.meta.bboxMm,
                                isAvailableOffline = true,
                            )
                        )
                    }
                }
            }
            combined
        }
    }

    fun getOfflineProjects(): List<SolidCraftProject> {
        val entries = loadValidOfflineEntries()
        return entries.values.map { entry ->
            val glb = File(glbCacheDir, entry.glbFileName)
            SolidCraftProject(
                id = entry.meta.id,
                name = entry.meta.name,
                displayPath = entry.meta.displayPath,
                folder = "Cached on device",
                modifiedMs = glb.lastModified(),
                sizeBytes = glb.length(),
                source = "offline",
                hasThumbnail = File(thumbCacheDir, "${entry.meta.id}.png").isFile,
                cachedBodyCount = entry.meta.bodyCount,
                cachedBboxMm = entry.meta.bboxMm,
                isAvailableOffline = true,
            )
        }.sortedByDescending { it.modifiedMs }
    }

    suspend fun fetchThumbnailBytes(
        server: BridgeServer?,
        projectId: String,
        preferCacheOnly: Boolean = false,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cached = File(thumbCacheDir, "$projectId.png")
        if (preferCacheOnly || server == null) {
            return@withContext if (cached.isFile) cached.readBytes() else null
        }
        val req = Request.Builder()
            .url("${server.baseUrl}/api/projects/$projectId/thumbnail")
            .build()
        val fetched = runCatching {
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        }.getOrNull()
        if (fetched != null && fetched.isNotEmpty()) {
            runCatching { cached.writeBytes(fetched) }
            return@withContext fetched
        }
        if (cached.isFile) cached.readBytes() else null
    }

    /**
     * Loads a model for 3D viewing with resilient offline fallback:
     * - If `preferOffline` is true (or `server == null`) and the model is cached locally,
     *   returns the cached GLB immediately with zero network wait.
     * - Otherwise queries the bridge and caches the downloaded GLB on device; if any step
     *   fails while off-network, transparently falls back to the cached copy.
     */
    suspend fun loadModel(
        server: BridgeServer?,
        projectId: String,
        quality: String = "standard",
        forceRefresh: Boolean = false,
        preferOffline: Boolean = false,
    ): LoadedModel = withContext(Dispatchers.IO) {
        if ((preferOffline || server == null) && !forceRefresh) {
            getOfflineModel(projectId)?.let { return@withContext it }
        }

        if (server != null) {
            return@withContext runCatching {
                val metaReq = Request.Builder()
                    .url("${server.baseUrl}/api/projects/$projectId/meta?quality=$quality&force=$forceRefresh")
                    .build()
                val meta = http.newCall(metaReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Export failed (HTTP ${resp.code}): ${resp.body?.string().orEmpty()}")
                    }
                    parseExportMeta(JSONObject(resp.body?.string() ?: "{}"))
                }
                downloadOrUseCachedGlb(server, meta)
            }.getOrElse { err ->
                getOfflineModel(projectId)?.let { cached ->
                    Log.i(TAG, "Bridge unreachable (${err.message}); using cached GLB for $projectId")
                    return@getOrElse cached
                }
                throw err
            }
        }

        getOfflineModel(projectId) ?: error("Offline and this model has not been cached yet")
    }

    suspend fun downloadOrUseCachedGlb(server: BridgeServer, meta: ExportMeta): LoadedModel =
        withContext(Dispatchers.IO) {
            val safeVersion = meta.version.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val fileName = "${meta.id}_${safeVersion}_${meta.quality}.glb"
            val target = File(glbCacheDir, fileName)

            if (!target.isFile || target.length() == 0L) {
                val url = if (meta.glbUrl.startsWith("http")) meta.glbUrl else "${server.baseUrl}${meta.glbUrl}"
                val req = Request.Builder().url(url).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Failed downloading GLB (HTTP ${resp.code})")
                    val tmp = File(glbCacheDir, ".tmp_$fileName")
                    resp.body!!.byteStream().use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                }
            }

            // Ensure thumbnail is also cached for offline browsing
            val thumbFile = File(thumbCacheDir, "${meta.id}.png")
            if (!thumbFile.isFile) {
                runCatching {
                    val tReq = Request.Builder()
                        .url("${server.baseUrl}/api/projects/${meta.id}/thumbnail")
                        .build()
                    http.newCall(tReq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            resp.body?.bytes()?.takeIf { it.isNotEmpty() }?.let { thumbFile.writeBytes(it) }
                        }
                    }
                }
            }

            // Clean up older versions of this project in cache
            glbCacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("${meta.id}_") && f.name != fileName) {
                    f.delete()
                }
            }

            saveOfflineEntry(OfflineIndexEntry(meta = meta, glbFileName = fileName))
            LoadedModel(meta = meta, localGlbFile = target, fromOfflineCache = false)
        }

    fun getOfflineModel(projectId: String): LoadedModel? {
        val entry = loadValidOfflineEntries()[projectId] ?: return null
        val file = File(glbCacheDir, entry.glbFileName)
        if (!file.isFile || file.length() == 0L) return null
        return LoadedModel(meta = entry.meta, localGlbFile = file, fromOfflineCache = true)
    }

    fun removeOfflineModel(projectId: String) {
        synchronized(indexLock) {
            val map = loadOfflineIndexLocked()
            val removed = map.remove(projectId)
            if (removed != null) {
                File(glbCacheDir, removed.glbFileName).delete()
            }
            glbCacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("${projectId}_")) f.delete()
            }
            File(thumbCacheDir, "$projectId.png").delete()
            writeOfflineIndexLocked(map)
        }
        publishCacheMetrics()
    }

    fun clearOfflineCache() {
        synchronized(indexLock) {
            glbCacheDir.listFiles()?.forEach { it.delete() }
            thumbCacheDir.listFiles()?.forEach { it.delete() }
            indexFile.delete()
        }
        publishCacheMetrics()
    }

    fun connectLiveUpdates(scope: CoroutineScope, server: BridgeServer?) {
        wsReconnectJob?.cancel()
        activeWebSocket?.close(1000, "Switching server")
        activeWebSocket = null
        currentWsServer = server

        if (server == null) {
            _connectionState.value = ConnectionState.DISCONNECTED
            return
        }

        wsReconnectJob = scope.launch(Dispatchers.IO) {
            while (isActive && currentWsServer == server) {
                _connectionState.value = ConnectionState.CONNECTING
                val closedSignal = MutableStateFlow(false)
                val req = Request.Builder().url(server.wsUrl).build()
                val ws = http.newWebSocket(
                    req,
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            Log.i(TAG, "WebSocket connected to ${server.wsUrl}")
                            _connectionState.value = ConnectionState.CONNECTED
                            sendSubscribe(webSocket, subscribedProjectId)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            handleWsMessage(text)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            _connectionState.value = ConnectionState.DISCONNECTED
                            closedSignal.value = true
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            Log.w(TAG, "WebSocket failure (${server.wsUrl}): ${t.message}")
                            _connectionState.value = ConnectionState.DISCONNECTED
                            closedSignal.value = true
                        }
                    },
                )
                activeWebSocket = ws
                while (isActive && !closedSignal.value && currentWsServer == server) {
                    delay(500)
                }
                if (isActive && currentWsServer == server) {
                    delay(3000)
                }
            }
        }
    }

    fun subscribeToProject(projectId: String?) {
        subscribedProjectId = projectId
        activeWebSocket?.let { sendSubscribe(it, projectId) }
    }

    private fun sendSubscribe(ws: WebSocket, projectId: String?) {
        val payload = JSONObject()
            .put("type", "subscribe")
            .put("project_id", projectId ?: JSONObject.NULL)
        ws.send(payload.toString())
    }

    private fun handleWsMessage(text: String) {
        runCatching {
            val json = JSONObject(text)
            when (json.optString("type")) {
                "model_updated" -> {
                    val pid = json.getString("project_id")
                    val meta = parseExportMeta(json.getJSONObject("meta"))
                    _events.tryEmit(BridgeEvent.ModelUpdated(pid, meta))
                }
                "projects_changed" -> _events.tryEmit(BridgeEvent.ProjectsChanged)
                "export_error" -> {
                    val pid = json.optString("project_id", "")
                    val err = json.optString("error", "Export failed")
                    _events.tryEmit(BridgeEvent.ExportError(pid, err))
                }
            }
        }.onFailure { Log.w(TAG, "Failed parsing WS message: ${it.message}") }
    }

    fun close() {
        wsReconnectJob?.cancel()
        activeWebSocket?.close(1000, "App closing")
        activeWebSocket = null
    }

    private data class OfflineIndexEntry(val meta: ExportMeta, val glbFileName: String)

    private fun loadValidOfflineEntries(): Map<String, OfflineIndexEntry> = synchronized(indexLock) {
        loadOfflineIndexLocked().filterValues { entry ->
            val f = File(glbCacheDir, entry.glbFileName)
            f.isFile && f.length() > 0L
        }
    }

    private fun computeCacheSummary(): OfflineCacheSummary {
        val valid = loadValidOfflineEntries()
        var bytes = 0L
        for (entry in valid.values) {
            bytes += File(glbCacheDir, entry.glbFileName).length()
            val thumb = File(thumbCacheDir, "${entry.meta.id}.png")
            if (thumb.isFile) bytes += thumb.length()
        }
        return OfflineCacheSummary(modelCount = valid.size, totalBytes = bytes)
    }

    private fun publishCacheMetrics() {
        _cachedProjectIds.value = loadValidOfflineEntries().keys
        _offlineCacheSummary.value = computeCacheSummary()
    }

    private fun loadOfflineIndexLocked(): MutableMap<String, OfflineIndexEntry> {
        if (!indexFile.isFile) return mutableMapOf()
        return runCatching {
            val root = JSONObject(indexFile.readText())
            val out = mutableMapOf<String, OfflineIndexEntry>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val obj = root.getJSONObject(id)
                val meta = parseExportMeta(obj.getJSONObject("meta"))
                val fileName = obj.getString("glb_file")
                out[id] = OfflineIndexEntry(meta, fileName)
            }
            out
        }.getOrDefault(mutableMapOf())
    }

    private fun saveOfflineEntry(entry: OfflineIndexEntry) {
        synchronized(indexLock) {
            val map = loadOfflineIndexLocked()
            map[entry.meta.id] = entry
            writeOfflineIndexLocked(map)
        }
        publishCacheMetrics()
    }

    private fun writeOfflineIndexLocked(map: Map<String, OfflineIndexEntry>) {
        val root = JSONObject()
        for ((id, item) in map) {
            root.put(
                id,
                JSONObject()
                    .put("glb_file", item.glbFileName)
                    .put("meta", serializeExportMeta(item.meta))
            )
        }
        runCatching {
            val tmp = File(cacheRoot, ".tmp_offline_index.json")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(indexFile)) {
                tmp.copyTo(indexFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun parseBbox(obj: JSONObject?): BboxMm? {
        if (obj == null) return null
        fun arr(key: String): List<Float> {
            val a = obj.optJSONArray(key) ?: return listOf(0f, 0f, 0f)
            return List(a.length()) { a.optDouble(it, 0.0).toFloat() }
        }
        return BboxMm(
            min = arr("min"),
            max = arr("max"),
            size = arr("size"),
            center = arr("center"),
        )
    }

    private fun parseExportMeta(json: JSONObject): ExportMeta {
        val bodiesArr = json.optJSONArray("bodies") ?: JSONArray()
        val bodyNames = buildList {
            for (i in 0 until bodiesArr.length()) {
                val b = bodiesArr.optJSONObject(i)
                if (b != null) add(b.optString("name", "Body ${i + 1}"))
            }
        }
        return ExportMeta(
            id = json.getString("id"),
            name = json.optString("name", "Model"),
            displayPath = json.optString("display_path", ""),
            version = json.optString("version", "0"),
            quality = json.optString("quality", "standard"),
            glbUrl = json.optString("glb_url", ""),
            glbSizeBytes = json.optLong("glb_size_bytes", 0L),
            bodyCount = json.optInt("body_count", bodyNames.size),
            bodyNames = bodyNames,
            bboxMm = parseBbox(json.optJSONObject("bbox_mm")),
            totalMassG = if (json.isNull("total_mass_g")) null else json.optDouble("total_mass_g").toFloat(),
            exportMs = json.optInt("export_ms", 0),
        )
    }

    private fun serializeExportMeta(meta: ExportMeta): JSONObject {
        val bodiesArr = JSONArray()
        meta.bodyNames.forEach { bodiesArr.put(JSONObject().put("name", it)) }
        val obj = JSONObject()
            .put("id", meta.id)
            .put("name", meta.name)
            .put("display_path", meta.displayPath)
            .put("version", meta.version)
            .put("quality", meta.quality)
            .put("glb_url", meta.glbUrl)
            .put("glb_size_bytes", meta.glbSizeBytes)
            .put("body_count", meta.bodyCount)
            .put("bodies", bodiesArr)
            .put("export_ms", meta.exportMs)
        meta.totalMassG?.let { obj.put("total_mass_g", it.toDouble()) }
        meta.bboxMm?.let { bbox ->
            obj.put(
                "bbox_mm",
                JSONObject()
                    .put("min", JSONArray(bbox.min.map { it.toDouble() }))
                    .put("max", JSONArray(bbox.max.map { it.toDouble() }))
                    .put("size", JSONArray(bbox.size.map { it.toDouble() }))
                    .put("center", JSONArray(bbox.center.map { it.toDouble() }))
            )
        }
        return obj
    }

    companion object {
        private const val TAG = "BridgeClient"
    }
}
