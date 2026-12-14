package com.galiais.agent.engine.server

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.engine.fs.TextCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLConnection
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

typealias AssetLoader = (String) -> ByteArray
data class WebMount(val id: String, val label: String, val root: File, val defaultRoot: String = "/")
data class PairedWebDevice(val id: String, val name: String, val remoteIp: String, val createdAtMs: Long, val lastSeenAtMs: Long)
data class QuickTransferItem(
    val token: String, val kind: String, val name: String, val size: Long, val sha256: String,
    val url: String, val expiresAtMs: Long,
)
data class QuickTransferResult(val file: File, val size: Long, val sha256: String)

private fun PairedWebDevice.json() = obj("id" to id, "name" to name, "remoteIp" to remoteIp,
    "createdAtMs" to createdAtMs, "lastSeenAtMs" to lastSeenAtMs)
private fun QuickTransferItem.json() = obj("token" to token, "kind" to kind, "name" to name, "size" to size,
    "sha256" to sha256, "url" to url, "expiresAtMs" to expiresAtMs)

private fun checkedName(name: String): String {
    require(name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.code < 32 })
    return name
}
private fun child(dir: String, name: String) = dir.trimEnd('/') + "/" + checkedName(name)

private class WebFiles(mounts: List<WebMount>) {
    val mounts = mounts.associateBy { it.id }
    fun resolve(scope: String, path: String, modify: Boolean = false, entry: Boolean = false): File {
        val mount = mounts[scope] ?: throw HttpError(400, "Unknown scope")
        val prefix = mount.defaultRoot.trimEnd('/')
        require(path.startsWith('/') && path.split('/').none { it == ".." } && '\u0000' !in path)
        if (prefix.isNotEmpty() && path != prefix && !path.startsWith("$prefix/")) refuse()
        val root = mount.root.canonicalFile
        val raw = File(root, path.removePrefix(prefix).trimStart('/'))
        // Unlink and rename operate on directory entries, including dangling links.
        val file = if (entry) {
            if (raw == root) refuse()
            File(requireNotNull(raw.parentFile).canonicalFile, checkedName(raw.name))
        } else raw.canonicalFile
        if (!file.inside(root) || isProtected(file) || (modify && file == root)) refuse()
        return file
    }
    fun entries(scope: String, raw: String): List<JSONObject> {
        val dir = resolve(scope, raw)
        return requireNotNull(dir.listFiles()) { "Directory required" }.mapNotNull { f ->
            val path = child(raw, f.name)
            val file = runCatching { resolve(scope, path) }.getOrNull() ?: return@mapNotNull null
            obj("scope" to scope, "path" to path, "name" to f.name, "isDirectory" to file.isDirectory,
                "isSymlink" to Files.isSymbolicLink(f.toPath()), "size" to file.length(), "lastModifiedMs" to file.lastModified())
        }
    }
    fun search(scope: String, raw: String, q: String): JSONArray {
        val found = JSONArray()
        val dirs = ArrayDeque<String>()
        dirs.add(raw)
        var visited = 0
        while (dirs.isNotEmpty() && visited < 20_000 && found.length() < 500) {
            for (entry in entries(scope, dirs.removeFirst())) {
                if (++visited > 20_000 || found.length() == 500) break
                if (entry.getString("name").contains(q, true)) found.put(entry)
                if (entry.getBoolean("isDirectory") && !entry.getBoolean("isSymlink")) dirs.add(entry.getString("path"))
            }
        }
        return found
    }
    fun zip(scope: String, paths: List<String>): Reply {
        require(paths.isNotEmpty())
        val names = HashSet<String>()
        val files = mutableListOf<Pair<String, File>>()
        fun collect(path: String, name: String, depth: Int) {
            require(depth < 128 && files.size < 20_000)
            if (!names.add(name)) return
            val file = resolve(scope, path)
            files.add((if (file.isDirectory) "$name/" else name) to file)
            if (file.isDirectory) {
                for (entry in entries(scope, path)) {
                    if (!entry.getBoolean("isSymlink")) collect(entry.getString("path"), child(name, entry.getString("name")), depth + 1)
                }
            } else regular(file)
        }
        for (p in paths.distinct()) collect(p, checkedName(p.trimEnd('/').substringAfterLast('/').ifEmpty { "root" }), 0)
        return Reply(200, "application/zip", null, mapOf("Content-Disposition" to "attachment; filename=\"$APP_NAME-bundle.zip\"")) { output ->
            val zip = ZipOutputStream(object : java.io.FilterOutputStream(output) {
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() = flush()
            })
            zip.use {
                files.forEach { (name, file) ->
                    zip.putNextEntry(ZipEntry(name))
                    if (!name.endsWith('/')) file.inputStream().use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }
}

private data class Ticket(val device: String, val scope: String, val path: String, val expires: Long,
                          val playbackIp: String? = null)
private data class Share(val item: QuickTransferItem, val open: () -> InputStream)
private class Upload(val file: File, val total: Int, val dir: File) {
    val parts = mutableSetOf<Int>()
    var completed = false
    var lastUse = System.currentTimeMillis()
}

class LanWebManagerServer(
    mounts: List<WebMount>, private val assetLoader: AssetLoader, private val tempDir: File,
    private val bookmarks: () -> JSONArray = { JSONArray() },
    private val clipboardRead: () -> String? = { null }, private val clipboardWrite: (String) -> Unit = {},
    private val lanAddress: () -> String = { MobileServerCoordinator.lanAddresses().firstOrNull() ?: "127.0.0.1" },
) {
    constructor(root: File, assetLoader: AssetLoader) : this(listOf(WebMount("workspace", "工作区", root)),
        assetLoader, File(requireNotNull(System.getProperty("java.io.tmpdir"))))
    private val files = WebFiles(mounts)
    private val sessions = mutableMapOf<String, PairedWebDevice>()
    private val tickets = mutableMapOf<String, Ticket>()
    private val attempts = mutableMapOf<String, Pair<Long, Int>>()
    private val uploads = mutableMapOf<Pair<String, String>, Upload>()
    private val shares = mutableMapOf<String, Share>()
    private val clipboard = ArrayDeque<String>()
    private val listener = HttpListener(::route)
    val boundPort = listener.port
    val port get() = boundPort.value
    private val codes = MutableStateFlow("")
    val pairingCodes = codes.asStateFlow()
    val pairingCode get() = codes.value
    private val paired = MutableStateFlow<List<PairedWebDevice>>(emptyList())
    val devices = paired.asStateFlow()
    private val items = MutableStateFlow<List<QuickTransferItem>>(emptyList())
    val quickTransfers = items.asStateFlow()
    private var customPin: String? = null
    @Volatile private var address = "127.0.0.1"

    @Synchronized fun start(port: Int = 18766, bindLan: Boolean = true): Int {
        if (this.port != 0) return this.port
        refreshPairingCode(customPin)
        address = if (bindLan) lanAddress() else "127.0.0.1"
        return listener.start(if (bindLan) "0.0.0.0" else "127.0.0.1", port)
    }
    @Synchronized fun refreshPairingCode(pin: String? = customPin): String {
        require(pin == null || pin.matches(Regex("[0-9]{4,12}")))
        customPin = pin
        var next: String
        do { next = pin ?: serverRandom.nextInt(1_000_000).toString().padStart(6, '0') } while (pin == null && next == codes.value)
        codes.value = next
        attempts.clear()
        return next
    }
    @Synchronized fun stop() {
        listener.stop()
        codes.value = ""
        sessions.clear()
        tickets.clear()
        attempts.clear()
        paired.value = emptyList()
        shares.clear()
        items.value = emptyList()
        clipboard.clear()
        uploads.values.forEach { it.dir.deleteRecursively() }
        uploads.clear()
    }
    @Synchronized fun revokeDevice(id: String) {
        sessions.entries.removeIf { it.value.id == id }
        tickets.entries.removeIf { it.value.device == id }
        paired.value = sessions.values.toList()
    }
    private fun route(req: Request): Reply {
        if (req.path == "/" && req.method == "GET") return bytesReply(assetLoader("web-workbench/index.html"), "text/html; charset=utf-8")
        if (req.path == "/api/auth/pair" && req.method == "POST") return pair(req.remoteIp, req.json())
        if (req.path.startsWith("/api/quick-transfer/") && req.method == "GET") return quickDownload(req)
        val device = authorize(req)
        return when {
            req.path.startsWith("/api/auth/") -> authRoute(req, device)
            req.path == "/api/scopes" && req.method == "GET" -> jsonReply(obj("scopes" to JSONArray(files.mounts.values.map {
                obj("id" to it.id, "label" to it.label, "defaultRoot" to it.defaultRoot)
            })))
            req.path == "/api/bookmarks" && req.method == "GET" -> jsonReply(obj("bookmarks" to bookmarks()))
            req.path == "/api/clipboard" -> clip(req)
            req.path == "/api/fs/upload" && req.method == "POST" -> upload(req, device.id)
            req.path.startsWith("/api/fs/") -> fsRoute(req)
            else -> missing()
        }
    }
    @Synchronized private fun pair(ip: String, data: JSONObject): Reply {
        val now = System.currentTimeMillis()
        attempts.entries.removeIf { it.value.first + 60_000 <= now }
        val (start, count) = attempts[ip] ?: (now to 0)
        if (count >= 8) throw HttpError(429, "Try again later")
        if (codes.value.isEmpty() || !MessageDigest.isEqual(data.getString("code").toByteArray(), codes.value.toByteArray())) {
            attempts[ip] = start to count + 1
            throw HttpError(401, "Invalid pairing code")
        }
        require(sessions.size < 128)
        attempts.remove(ip)
        val token = secret()
        val device = PairedWebDevice(UUID.randomUUID().toString(), data.optString("deviceName", "Browser").take(128), ip, now, now)
        sessions[digest(token).hex()] = device
        paired.value = sessions.values.toList()
        return jsonReply(obj("deviceId" to device.id, "token" to token))
    }
    @Synchronized private fun authorize(req: Request): PairedWebDevice {
        val now = System.currentTimeMillis()
        val key = req.headers["x-galiais-token"]?.let { digest(it).hex() } ?: run {
            if (req.method !in setOf("GET", "HEAD") || req.path !in setOf("/api/fs/download", "/api/fs/read")) null else {
                val ticket = tickets[req.query["ticket"]]
                if (ticket == null || ticket.expires <= now || ticket.scope != req.query["scope"] || ticket.path != req.query["path"]) null
                else {
                    if (ticket.playbackIp == null) tickets.remove(req.query["ticket"])
                    else if (req.remoteIp != ticket.playbackIp || req.path != "/api/fs/download" || req.query["download"] == "1") {
                        throw HttpError(401, "Invalid playback ticket")
                    }
                    sessions.entries.firstOrNull { it.value.id == ticket.device }?.key
                }
            }
        }
        val device = sessions[key] ?: throw HttpError(401, "Pairing required")
        val seen = device.copy(lastSeenAtMs = now)
        sessions[requireNotNull(key)] = seen
        paired.value = sessions.values.toList()
        return seen
    }
    private fun authRoute(req: Request, device: PairedWebDevice): Reply = when {
        req.path == "/api/auth/status" && req.method == "GET" -> jsonReply(obj("authenticated" to true, "device" to device.json()))
        req.path == "/api/auth/devices" && req.method == "GET" -> jsonReply(obj("devices" to JSONArray(devices.value.map { it.json() })))
        req.path.startsWith("/api/auth/devices/") && req.method == "DELETE" -> {
            revokeDevice(req.path.substringAfterLast('/'))
            jsonReply(obj("ok" to true))
        }
        req.path == "/api/auth/content-ticket" && req.method == "POST" -> issueTicket(device, req.json())
        else -> missing()
    }
    @Synchronized private fun issueTicket(device: PairedWebDevice, data: JSONObject): Reply {
        val scope = data.getString("scope")
        val path = data.getString("path")
        regular(files.resolve(scope, path))
        val now = System.currentTimeMillis()
        tickets.entries.removeIf { it.value.expires <= now }
        require(tickets.size < 1024)
        val key = secret()
        val playback = data.optBoolean("playback")
        val expires = now + if (playback) 30 * 60_000L else 30_000L
        tickets[key] = Ticket(device.id, scope, path, expires, if (playback) device.remoteIp else null)
        return jsonReply(obj("ticket" to key, "expiresAtMs" to expires))
    }
    private fun clip(req: Request): Reply {
        val value = when (req.method) {
            "POST" -> req.json().getString("text").also(clipboardWrite)
            "GET" -> clipboardRead()
            else -> throw HttpError(405, "GET or POST required")
        }
        synchronized(clipboard) {
            if (value != null && value != clipboard.firstOrNull()) {
                clipboard.addFirst(value)
                if (clipboard.size > 30) clipboard.removeLast()
            }
            return jsonReply(obj("text" to clipboard.firstOrNull().orEmpty(), "history" to JSONArray(clipboard.toList())))
        }
    }
    private fun fsRoute(req: Request): Reply {
        if (req.method !in setOf("GET", "HEAD")) return fsMutation(req)
        val scope = req.query.getValue("scope")
        val path = req.query.getValue("path")
        val file = files.resolve(scope, path)
        return when (req.path) {
            "/api/fs/list" -> jsonReply(obj("scope" to scope, "path" to path, "entries" to JSONArray(files.entries(scope, path))))
            "/api/fs/read" -> {
                val bytes = regular(file).inputStream().use { it.inlineBytes() }
                val content = decodeWebText(bytes)
                if (content == null) jsonReply(obj("binary" to true, "hexPreview" to bytes.take(256).toByteArray().hex()))
                else jsonReply(obj("binary" to false, "content" to content, "version" to digest(content).hex()))
            }
            "/api/fs/search" -> jsonReply(obj("entries" to files.search(scope, path, req.query.getValue("q"))))
            "/api/fs/download" -> {
                val reply = rangeReply(req, regular(file).length(), URLConnection.guessContentTypeFromName(file.name)
                    ?: "application/octet-stream") { offset, _ -> regular(files.resolve(scope, path)).openAt(offset) }
                if (req.query["download"] == "1") reply.copy(headers = reply.headers +
                    ("Content-Disposition" to "attachment; filename*=UTF-8''${encode(file.name)}")) else reply
            }
            else -> missing()
        }
    }
    private val mutationLock = Any()

    private fun decodeWebText(bytes: ByteArray): String? = try {
        if (0.toByte() in bytes) null else Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { null }

    private fun fsMutation(req: Request): Reply {
        val data = req.json()
        val scope = data.getString("scope")
        if (req.path == "/api/fs/download-zip" && req.method == "POST") return files.zip(scope, data.getJSONArray("paths").strings())
        return synchronized(mutationLock) { mutate(req, data, scope) }
    }

    private fun mutate(req: Request, data: JSONObject, scope: String): Reply {
        fun entry(path: String) = files.resolve(scope, path, modify = true, entry = true)
        when ("${req.method} ${req.path}") {
            "POST /api/fs/create" -> {
                try {
                    Files.createFile(entry(data.getString("path")).toPath())
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    throw HttpError(409, "同名文件已存在")
                }
            }
            "PUT /api/fs/write" -> {
                val target = files.resolve(scope, data.getString("path"), true)
                val content = data.getString("content")
                if (target.exists()) {
                    val old = regular(target).inputStream().use { decodeWebText(it.inlineBytes()) }
                        ?: throw HttpError(415, "仅支持编辑 UTF-8 文本")
                    if (data.optString("version") != digest(old).hex()) throw HttpError(409, "文件已更改，请重新打开")
                } else if (data.has("version")) throw HttpError(409, "文件已被移动或删除")
                atomicFile(target) { it.writeText(content) }
                return jsonReply(obj("ok" to true, "version" to digest(content).hex()))
            }
            "POST /api/fs/mkdir" -> {
                val path = if (data.has("name")) child(data.getString("dirPath"), data.getString("name")) else data.getString("path")
                Files.createDirectory(files.resolve(scope, path, true).toPath())
            }
            "POST /api/fs/rename" -> {
                val path = data.getString("path")
                val to = child(path.substringBeforeLast('/'), data.getString("newName"))
                Files.move(entry(path).toPath(), entry(to).toPath())
            }
            "POST /api/fs/delete" -> {
                val paths = data.optJSONArray("paths")?.strings() ?: listOf(data.getString("path"))
                paths.map(::entry).distinct().forEach { deleteTree(it) }
            }
            else -> missing()
        }
        return jsonReply(obj("ok" to true))
    }
    private fun deleteTree(file: File) {
        Files.walk(file.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }


    private fun upload(req: Request, deviceId: String): Reply {
        fun param(key: String): String? {
            val dashed = key.replace(Regex("[A-Z]")) { "-" + it.value.lowercase() }
            return req.query[key] ?: req.headers["x-galiais-$dashed"] ?: req.headers["x-$dashed"] ?: req.headers[key.lowercase()]
        }
        val scope = requireNotNull(param("scope"))
        val path = child(param("dirPath") ?: "/", requireNotNull(param("fileName")))
        val file = files.resolve(scope, path, true)
        val id = param("uploadId")
        if (id == null) {
            require(param("chunkIndex") == null && param("chunkTotal") == null)
            atomicFile(file) { tmp -> tmp.outputStream().use { req.body.copyTo(it) }; files.resolve(scope, path, true) }
            return jsonReply(obj("complete" to true, "size" to file.length()))
        }
        require(id.length in 1..128)
        val total = requireNotNull(param("chunkTotal")).toInt()
        val index = requireNotNull(param("chunkIndex")).toInt()
        require(total in 1..100_000 && index in 0 until total)
        val upload = synchronized(this) {
            val now = System.currentTimeMillis()
            uploads.entries.removeIf { (_, u) ->
                if (now - u.lastUse > 600_000) { u.dir.deleteRecursively(); true } else false
            }
            uploads.getOrPut(deviceId to id) {
                require(uploads.size < 128)
                tempDir.mkdirs()
                Upload(file, total, Files.createTempDirectory(tempDir.toPath(), ".galiais-stage-").toFile())
            }.also { it.lastUse = now }
        }
        synchronized(upload) {
            require(upload.file == file && upload.total == total) { "Upload target changed" }
            if (!upload.completed) {
                val part = File(upload.dir, index.toString())
                atomicFile(part) { tmp -> tmp.outputStream().use { req.body.copyTo(it) } }
                upload.parts.add(index)
                if (upload.parts.size == total) {
                    atomicFile(files.resolve(scope, path, true)) { tmp ->
                        tmp.outputStream().buffered().use { out ->
                            repeat(total) { i -> File(upload.dir, i.toString()).inputStream().use { it.copyTo(out) } }
                        }
                    }
                    upload.completed = true
                    upload.dir.deleteRecursively()
                }
            }
            return jsonReply(obj("complete" to upload.completed, "received" to upload.parts.size))
        }
    }

    fun createQuickShareFile(scope: String, path: String): QuickTransferItem {
        val file = regular(files.resolve(scope, path))
        return share("file", file.name, file.length(), TextCodec.sha256File(file)) {
            regular(files.resolve(scope, path)).inputStream()
        }
    }
    fun createQuickShareText(text: String): QuickTransferItem {
        val bytes = text.toByteArray()
        return share("text", "text.txt", bytes.size.toLong(), digest(text).hex()) { bytes.inputStream() }
    }
    @Synchronized private fun share(kind: String, name: String, size: Long, hash: String, open: () -> InputStream): QuickTransferItem {
        check(port > 0) { "Web server is stopped" }
        pruneShares()
        require(shares.size < 128)
        val token = secret()
        val item = QuickTransferItem(token, kind, name, size, hash, "http://$address:$port/api/quick-transfer/$token",
            System.currentTimeMillis() + 600_000)
        shares[token] = Share(item, open)
        items.value = shares.values.map { it.item }
        return item
    }
    @Synchronized internal fun pruneShares() {
        val now = System.currentTimeMillis()
        if (shares.entries.removeIf { it.value.item.expiresAtMs <= now }) items.value = shares.values.map { it.item }
    }
    private fun quickDownload(req: Request): Reply {
        val share = synchronized(this) { pruneShares(); shares[req.path.substringAfterLast('/')] } ?: missing()
        val item = share.item
        val headers = mapOf("X-Galiais-Sha256" to item.sha256)
        if (req.query["download"] != "1") return jsonReply(item.json()).copy(headers = headers)
        return Reply(200, "application/octet-stream", item.size, headers + ("Content-Disposition" to
            "attachment; filename*=UTF-8''${encode(item.name)}")) { out -> share.open().use { copyExactly(it, out, item.size) } }
    }
    fun receiveQuickTransferFromUrl(url: String, destFile: File): QuickTransferResult {
        val uri = URI(url)
        val host = uri.host
        require(uri.scheme in setOf("http", "https") && host != null && uri.userInfo == null &&
            uri.rawPath.matches(Regex("/api/quick-transfer/[a-zA-Z0-9_-]+")))
        if (uri.scheme == "http") {
            return receiveQuickTransferOverHttpSocket(uri, host, destFile)
        }
        val remote = URI(uri.scheme, null, host, uri.port, uri.path, "download=1", null).toURL().openConnection() as HttpURLConnection
        try {
            remote.instanceFollowRedirects = false
            remote.connectTimeout = 10_000
            remote.readTimeout = 30_000
            require(remote.responseCode == 200) { "Quick transfer returned HTTP ${remote.responseCode}" }
            val hash = remote.getHeaderField("X-Galiais-Sha256")?.lowercase()
            require(hash != null && hash.matches(Regex("[0-9a-f]{64}"))) { "Missing SHA-256" }
            var size = 0L
            atomicFile(destFile) { tmp ->
                val digest = MessageDigest.getInstance("SHA-256")
                size = DigestInputStream(remote.inputStream, digest).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                require((remote.contentLengthLong < 0 || remote.contentLengthLong == size) && digest.digest().hex() == hash) {
                    "Quick transfer integrity check failed"
                }
            }
            return QuickTransferResult(destFile, size, hash)
        } finally { remote.disconnect() }
    }

    /** 局域网纯 HTTP 直连读取（绕过 Android 全局 cleartextTrafficPermitted=false 对内网 IP 的拦截，同时不放松外网 HTTPS 策略）。 */
    private fun receiveQuickTransferOverHttpSocket(uri: URI, host: String, destFile: File): QuickTransferResult {
        val targetPort = if (uri.port > 0) uri.port else 80
        val socket = java.net.Socket()
        socket.connect(java.net.InetSocketAddress(host, targetPort), 10_000)
        socket.soTimeout = 30_000
        return socket.use { conn ->
            val req = "GET ${uri.rawPath}?download=1 HTTP/1.1\r\nHost: $host:$targetPort\r\nConnection: close\r\n\r\n"
            conn.getOutputStream().apply { write(req.toByteArray(Charsets.US_ASCII)); flush() }
            val input = conn.getInputStream().buffered()
            fun readAsciiLine(): String {
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val b = input.read()
                    if (b == -1 || b == '\n'.code) break
                    if (b != '\r'.code) out.write(b)
                }
                return out.toString("ISO-8859-1")
            }
            val statusLine = readAsciiLine()
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            require(statusCode == 200) { "Quick transfer returned HTTP $statusCode" }
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine()
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val hash = headers["x-galiais-sha256"]?.lowercase()
            require(hash != null && hash.matches(Regex("[0-9a-f]{64}"))) { "Missing SHA-256" }
            val expectedLength = headers["content-length"]?.toLongOrNull() ?: -1L
            var size = 0L
            atomicFile(destFile) { tmp ->
                val digest = MessageDigest.getInstance("SHA-256")
                tmp.outputStream().buffered().use { out ->
                    val digIn = DigestInputStream(input, digest)
                    if (expectedLength >= 0L) {
                        copyExactly(digIn, out, expectedLength)
                        size = expectedLength
                    } else {
                        size = digIn.copyTo(out)
                    }
                }
                require((expectedLength < 0L || expectedLength == size) && digest.digest().hex() == hash) {
                    "Quick transfer integrity check failed"
                }
            }
            QuickTransferResult(destFile, size, hash)
        }
    }
}
