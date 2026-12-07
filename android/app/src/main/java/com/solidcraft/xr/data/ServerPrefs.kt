package com.solidcraft.xr.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class ServerPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("solidcraft_xr_prefs", Context.MODE_PRIVATE)

    fun getLastServer(): BridgeServer? {
        val host = prefs.getString(KEY_LAST_HOST, null) ?: return null
        val port = prefs.getInt(KEY_LAST_PORT, 8765)
        val name = prefs.getString(KEY_LAST_NAME, host) ?: host
        return BridgeServer(name = name, host = host, port = port, source = "saved")
    }

    fun saveLastServer(server: BridgeServer) {
        prefs.edit()
            .putString(KEY_LAST_HOST, server.host)
            .putInt(KEY_LAST_PORT, server.port)
            .putString(KEY_LAST_NAME, server.name)
            .apply()
        addManualServerIfMissing(server)
    }

    fun getSavedServers(): List<BridgeServer> {
        val raw = prefs.getString(KEY_SAVED_SERVERS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        BridgeServer(
                            name = o.optString("name", o.getString("host")),
                            host = o.getString("host"),
                            port = o.optInt("port", 8765),
                            source = "saved",
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addManualServerIfMissing(server: BridgeServer) {
        val list = getSavedServers().toMutableList()
        list.removeAll { it.host == server.host && it.port == server.port }
        list.add(0, server.copy(source = "saved"))
        val trimmed = list.take(8)
        val arr = JSONArray()
        for (s in trimmed) {
            arr.put(
                JSONObject()
                    .put("name", s.name)
                    .put("host", s.host)
                    .put("port", s.port)
            )
        }
        prefs.edit().putString(KEY_SAVED_SERVERS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_LAST_HOST = "last_host"
        private const val KEY_LAST_PORT = "last_port"
        private const val KEY_LAST_NAME = "last_name"
        private const val KEY_SAVED_SERVERS = "saved_servers"
    }
}
