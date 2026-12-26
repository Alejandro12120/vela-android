package io.github.alejandro12120.vela.servers

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Versioned app-private JSON. Serialize read/modify/write across all wrapper instances. */
class ServerStore(directory: File) {
    private val file = AtomicFile(File(directory, "servers.json"))

    suspend fun load(): List<Server> = withContext(Dispatchers.IO) {
        mutex.withLock { read() }
    }

    suspend fun save(server: Server): List<Server> = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(validHost(server.host) && server.port in 1..65535)
            require(server.id.isNotBlank() && server.user.isNotBlank())
            require(server.usesPassword || server.keyId.isNotBlank())
            require(validInitialRemotePath(server.initialRemotePath))
            val normalized = server.copy(
                keyId = if (server.usesPassword) "" else server.keyId,
                initialRemotePath = server.initialRemotePath.trim(),
            )
            val servers = read().toMutableList()
            val index = servers.indexOfFirst { it.id == normalized.id }
            if (index < 0) servers.add(normalized) else servers[index] = normalized
            write(servers)
            servers
        }
    }

    suspend fun delete(id: String): List<Server> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val servers = read().filterNot { it.id == id }
            write(servers)
            servers
        }
    }

    private fun read(): List<Server> {
        val text = try {
            file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (missing: FileNotFoundException) {
            // A read failure for an existing file must not turn into an empty, overwritable list.
            if (file.baseFile.exists()) throw missing
            return emptyList()
        }
        val root = JSONObject(text)
        check(root.getInt("version") == 1) { "Unsupported server store version" }
        val items = root.getJSONArray("servers")
        return List(items.length()) { index ->
            val item = items.getJSONObject(index)
            val auth = when (item.optString("auth", "key")) {
                "key" -> ServerAuth.KEY
                "password" -> ServerAuth.PASSWORD
                else -> error("Unsupported server auth mode")
            }
            val keyId = if (auth == ServerAuth.PASSWORD) "" else item.getString("keyId")
            val initialRemotePath = item.optString("initialRemotePath", "").trim()
            Server(
                item.getString("id"), item.getString("name"), item.getString("host"),
                item.getInt("port"), item.getString("user"), keyId, auth, initialRemotePath,
            )
        }.also { servers ->
            check(servers.map { it.id }.distinct().size == servers.size)
            check(servers.all {
                it.id.isNotBlank() && validHost(it.host) && it.port in 1..65535 &&
                    it.user.isNotBlank() && (it.usesPassword || it.keyId.isNotBlank()) &&
                    validInitialRemotePath(it.initialRemotePath)
            })
        }
    }

    private fun write(servers: List<Server>) {
        val items = JSONArray()
        servers.forEach { server ->
            items.put(JSONObject().apply {
                put("id", server.id)
                put("name", server.name)
                put("host", server.host)
                put("port", server.port)
                put("user", server.user)
                put("keyId", if (server.usesPassword) "" else server.keyId)
                put("auth", if (server.usesPassword) "password" else "key")
                if (server.initialRemotePath.isNotEmpty()) put("initialRemotePath", server.initialRemotePath)
            })
        }
        val bytes = JSONObject().put("version", 1).put("servers", items).toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    companion object {
        private val mutex = Mutex()
    }
}
