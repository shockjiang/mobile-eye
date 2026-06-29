package com.shock.mobileeye

import android.content.Context
import android.os.Environment
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Hosts a TianYan-shaped HTTP API plus a bundled minimal frontend.
 * Endpoints (all under /api):
 *   GET  /health                      → {"status":"ok"}
 *   GET  /directory?path=...          → directory listing
 *   GET  /file?path=...               → raw file bytes (Range supported)
 *   GET  /video?path=...              → alias of /file (Range supported)
 *   POST /upload                      → multipart upload to ?dir=...
 * Everything else falls through to assets/web/, with index.html as SPA fallback.
 */
class WebServer(private val ctx: Context, port: Int) : NanoHTTPD(port) {
    private val TAG = "WebServer"

    init {
        // Multi-GB uploads will overflow the internal /data tmpdir; push them to
        // the app's external cache instead (tens of GB available on /sdcard).
        val tmpDir = (ctx.externalCacheDir ?: ctx.cacheDir).let { File(it, "uploads").apply { mkdirs() } }
        setTempFileManagerFactory {
            object : DefaultTempFileManager() {
                override fun createTempFile(filename_hint: String?): TempFile {
                    return DefaultTempFile(tmpDir)
                }
            }
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        return try {
            when {
                uri == "/api/health"     -> jsonOk("""{"status":"ok"}""")
                uri == "/api/roots"      -> handleRoots()
                uri == "/api/directory"  -> handleDirectory(session)
                uri == "/api/file"       -> handleFile(session, asAttachment = false)
                uri == "/api/video"      -> handleFile(session, asAttachment = false)
                uri == "/api/upload"     -> handleUpload(session)
                uri == "/api/rename"     -> handleRename(session)
                uri.startsWith("/api/")  -> json(Response.Status.NOT_FOUND, """{"error":"unknown endpoint"}""")
                else                     -> serveAsset(uri)
            }
        } catch (e: Exception) {
            Log.e(TAG, "serve($uri) failed", e)
            json(Response.Status.INTERNAL_ERROR, """{"error":${q(e.message ?: "internal error")}}""")
        }
    }

    // --- /api/roots --------------------------------------------------------
    private fun handleRoots(): Response {
        val (def, candidates) = detectRoots()
        val arr = JSONArray().apply { candidates.forEach { put(it) } }
        val o = JSONObject().put("default", def).put("candidates", arr)
        return jsonOk(o.toString())
    }

    /**
     * Pick a sensible default root that exists across Android variants:
     *   - /sdcard (user-friendly symlink on most devices)
     *   - /storage/emulated/0 (canonical primary external storage, API 17+)
     *   - /storage/self/primary (newer)
     *   - whatever Environment.getExternalStorageDirectory() reports
     *   - extra mounted volumes via getExternalFilesDirs()
     */
    private fun detectRoots(): Pair<String, List<String>> {
        val seen = LinkedHashSet<String>()
        val add = { p: String? ->
            if (!p.isNullOrBlank() && File(p).isDirectory && File(p).canRead()) seen.add(p)
            Unit
        }
        add("/sdcard")
        add(Environment.getExternalStorageDirectory()?.absolutePath)
        add("/storage/emulated/0")
        add("/storage/self/primary")
        // Removable SD cards / OTG: walk up from each external files dir to its mount root
        runCatching {
            ctx.getExternalFilesDirs(null).forEach { f ->
                if (f == null) return@forEach
                var p: File? = f
                // …/Android/data/<pkg>/files → climb 4 parents to the volume root
                repeat(4) { p = p?.parentFile }
                add(p?.absolutePath)
            }
        }
        val list = seen.toList()
        val default = list.firstOrNull() ?: "/sdcard"
        return default to list
    }

    // --- /api/directory ----------------------------------------------------
    private fun handleDirectory(session: IHTTPSession): Response {
        val (defaultRoot, _) = detectRoots()
        val raw = session.parameters["path"]?.firstOrNull()?.ifBlank { null } ?: defaultRoot
        // Clamp: never navigate above any known root (root listing would expose denied system dirs).
        val path = if (isUnderRoot(File(raw))) raw else defaultRoot
        val dir = File(path)
        if (!dir.isDirectory) return json(Response.Status.BAD_REQUEST, """{"error":"not a directory: $path"}""")

        data class Entry(val name: String, val isDir: Boolean, val size: Long, val mtime: Long)
        val children = dir.listFiles() ?: emptyArray()
        val entries = ArrayList<Entry>(children.size)
        for (f in children) {
            var isDir = false; var size = 0L; var mtime = 0L
            try {
                val a = Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                isDir = a.isDirectory; size = a.size(); mtime = a.lastModifiedTime().toMillis()
            } catch (_: Exception) {
                // Permission denied / broken symlink — fall back to one cheap call
                isDir = f.isDirectory
            }
            entries.add(Entry(f.name, isDir, if (isDir) 0L else size, mtime))
        }
        entries.sortWith(compareBy({ !it.isDir }, { it.name.lowercase() }))

        val items = JSONArray()
        for (e in entries) {
            val o = JSONObject()
            o.put("name", e.name); o.put("is_dir", e.isDir); o.put("size", e.size); o.put("mtime", e.mtime)
            items.put(o)
        }
        val root = JSONObject()
        root.put("path", dir.absolutePath)
        root.put("parent", dir.parent ?: "")
        root.put("items", items)
        return jsonOk(root.toString())
    }

    // --- /api/file (Range-aware) -------------------------------------------
    private fun handleFile(session: IHTTPSession, asAttachment: Boolean): Response {
        val path = session.parameters["path"]?.firstOrNull()
            ?: return json(Response.Status.BAD_REQUEST, """{"error":"path required"}""")
        // Allow forcing a download regardless of the route used (e.g. /api/file?download=1)
        val forceAttach = asAttachment ||
            session.parameters["download"]?.firstOrNull()?.let { it == "1" || it.equals("true", true) } == true
        val file = File(path)
        if (!file.isFile) return json(Response.Status.NOT_FOUND, """{"error":"not a file"}""")
        if (!isUnderRoot(file)) return json(Response.Status.FORBIDDEN, """{"error":"path not allowed"}""")

        val total = file.length()
        val mime = guessMime(file.name)
        val range = session.headers["range"]

        return if (range != null && range.startsWith("bytes=")) {
            val span = range.removePrefix("bytes=").split('-', limit = 2)
            val start = span.getOrNull(0)?.toLongOrNull() ?: 0L
            val end = span.getOrNull(1)?.toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
            if (start > end || start >= total) {
                val r = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "")
                r.addHeader("Content-Range", "bytes */$total")
                r
            } else {
                val len = end - start + 1
                val fis = FileInputStream(file).apply { skip(start) }
                val r = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, fis, len)
                r.addHeader("Accept-Ranges", "bytes")
                r.addHeader("Content-Range", "bytes $start-$end/$total")
                if (forceAttach) r.addHeader("Content-Disposition", "attachment; filename=\"${file.name}\"")
                r
            }
        } else {
            val r = newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(file), total)
            r.addHeader("Accept-Ranges", "bytes")
            if (forceAttach) r.addHeader("Content-Disposition", "attachment; filename=\"${file.name}\"")
            r
        }
    }

    // --- /api/rename -------------------------------------------------------
    private fun handleRename(session: IHTTPSession): Response {
        if (session.method != Method.POST) return json(Response.Status.METHOD_NOT_ALLOWED, """{"error":"POST only"}""")
        val bodyJson = readJsonBody(session) ?: return json(Response.Status.BAD_REQUEST, """{"error":"invalid JSON body"}""")
        val path = bodyJson.optString("path", "")
        val newName = bodyJson.optString("new_name", "").trim()
        if (path.isBlank()) return json(Response.Status.BAD_REQUEST, """{"error":"path required"}""")
        if (newName.isBlank() || newName.contains('/') || newName.contains('\\') || newName == "." || newName == "..")
            return json(Response.Status.BAD_REQUEST, """{"error":"new_name must be a plain basename"}""")
        val src = File(path)
        if (!src.exists()) return json(Response.Status.NOT_FOUND, """{"error":"path not found"}""")
        if (!isUnderRoot(src)) return json(Response.Status.FORBIDDEN, """{"error":"path not allowed"}""")
        val dst = File(src.parentFile, newName)
        if (!isUnderRoot(dst)) return json(Response.Status.FORBIDDEN, """{"error":"dest not allowed"}""")
        if (dst.absolutePath == src.absolutePath) {
            return jsonOk("""{"old_path":${q(src.absolutePath)},"new_path":${q(src.absolutePath)},"name":${q(newName)}}""")
        }
        if (dst.exists()) return json(Response.Status.CONFLICT, """{"error":"already exists"}""")
        return if (src.renameTo(dst)) {
            val o = JSONObject()
            o.put("old_path", src.absolutePath); o.put("new_path", dst.absolutePath)
            o.put("name", newName); o.put("parent", src.parentFile?.absolutePath ?: "")
            o.put("type", if (dst.isDirectory) "directory" else "file")
            jsonOk(o.toString())
        } else {
            json(Response.Status.INTERNAL_ERROR, """{"error":"rename failed"}""")
        }
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject? {
        return try {
            val len = session.headers["content-length"]?.toIntOrNull() ?: return null
            if (len <= 0 || len > 1_000_000) return null
            val buf = ByteArray(len); var read = 0
            val stream = session.inputStream
            while (read < len) {
                val n = stream.read(buf, read, len - read)
                if (n < 0) break
                read += n
            }
            JSONObject(String(buf, 0, read, Charsets.UTF_8))
        } catch (_: Exception) { null }
    }

    // --- /api/upload (multipart) -------------------------------------------
    private fun handleUpload(session: IHTTPSession): Response {
        if (session.method != Method.POST) return json(Response.Status.METHOD_NOT_ALLOWED, """{"error":"POST only"}""")
        val files = HashMap<String, String>()
        session.parseBody(files)  // writes uploaded parts to temp files, fills `files` with field→tmp path
        val params = session.parameters

        val dest = params["dir"]?.firstOrNull()?.ifBlank { null }
            ?: return json(Response.Status.BAD_REQUEST, """{"error":"dir required"}""")
        val destDir = File(dest)
        if (!destDir.exists() && !destDir.mkdirs()) {
            return json(Response.Status.BAD_REQUEST, """{"error":"cannot create dir"}""")
        }
        if (!destDir.isDirectory) return json(Response.Status.BAD_REQUEST, """{"error":"dir is not a directory"}""")
        if (!isUnderRoot(destDir)) return json(Response.Status.FORBIDDEN, """{"error":"dir not allowed"}""")
        val overwrite = (params["overwrite"]?.firstOrNull() ?: "false").lowercase() == "true"

        val uploaded = JSONArray()
        val skipped = JSONArray()
        val paths = params["paths"] ?: emptyList()
        val fileFieldNames = params["files"] ?: emptyList()  // these are the *original* filenames

        // NanoHTTPD puts each upload part into `files` keyed by form field name.
        // For repeated "files" field, fields end up like "files", "files_1", etc.
        // (depending on version). Iterate over `files` map directly.
        var i = 0
        for ((field, tmpPath) in files) {
            // skip non-file form fields
            if (!field.startsWith("files")) continue
            val origName = fileFieldNames.getOrNull(i) ?: "upload_$i"
            val rel = paths.getOrNull(i)?.ifBlank { null } ?: origName
            i++
            val dest2 = safeChild(destDir, rel)
            if (dest2 == null) {
                skipped.put(JSONObject().put("name", rel).put("reason", "invalid path"))
                continue
            }
            if (dest2.exists() && !overwrite) {
                skipped.put(JSONObject().put("name", dest2.relativeTo(destDir).path).put("reason", "already exists"))
                continue
            }
            try {
                dest2.parentFile?.mkdirs()
                val tmp = File(tmpPath)
                // Same-filesystem move is O(1); copyTo would re-write GB of data.
                val moved = try {
                    Files.move(tmp.toPath(), dest2.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    true
                } catch (_: Exception) { false }
                if (!moved) {
                    tmp.copyTo(dest2, overwrite = true)
                    runCatching { tmp.delete() }
                }
                val o = JSONObject()
                o.put("name", dest2.relativeTo(destDir).path)
                o.put("size", dest2.length())
                o.put("path", dest2.absolutePath)
                uploaded.put(o)
            } catch (e: Exception) {
                skipped.put(JSONObject().put("name", rel).put("reason", "${e.javaClass.simpleName}: ${e.message}"))
            }
        }

        val out = JSONObject()
        out.put("uploaded", uploaded)
        out.put("skipped", skipped)
        out.put("dir", destDir.absolutePath)
        return jsonOk(out.toString())
    }

    // --- static assets -----------------------------------------------------
    private fun serveAsset(uri: String): Response {
        val raw = if (uri == "/") "web/index.html" else "web${uri}"
        val stream = try { ctx.assets.open(raw) } catch (e: Exception) { null }
        return if (stream != null) {
            streamResponse(stream, guessMime(raw))
        } else {
            // SPA fallback
            try {
                val idx = ctx.assets.open("web/index.html")
                streamResponse(idx, "text/html")
            } catch (e: Exception) {
                json(Response.Status.NOT_FOUND, """{"error":"not found"}""")
            }
        }
    }

    private fun streamResponse(stream: InputStream, mime: String): Response {
        val bytes = stream.use { it.readBytes() }
        val r = newFixedLengthResponse(Response.Status.OK, mime, bytes.inputStream(), bytes.size.toLong())
        r.addHeader("Cache-Control", "no-cache")
        return r
    }

    // --- helpers -----------------------------------------------------------
    private fun isUnderRoot(file: File): Boolean {
        // With MANAGE_EXTERNAL_STORAGE we allow anything inside /sdcard or /storage.
        val canon = file.canonicalPath
        return canon.startsWith("/sdcard") || canon.startsWith("/storage")
    }

    private fun safeChild(root: File, rel: String): File? {
        val cleaned = rel.replace('\\', '/').trim().trimStart('/')
        if (cleaned.isEmpty() || cleaned.split('/').any { it == ".." || it == "." }) return null
        val dest = File(root, cleaned)
        val rootCanon = root.canonicalPath
        val destCanon = try { dest.canonicalFile.absolutePath } catch (_: Exception) { return null }
        return if (destCanon == rootCanon || destCanon.startsWith("$rootCanon/")) dest else null
    }

    private fun jsonOk(body: String) = json(Response.Status.OK, body)
    private fun json(status: Response.IStatus, body: String): Response {
        val r = newFixedLengthResponse(status, "application/json; charset=utf-8", body)
        r.addHeader("Cache-Control", "no-cache")
        return r
    }
    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    companion object {
        fun guessMime(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "html", "htm" -> "text/html; charset=utf-8"
                "js"          -> "application/javascript; charset=utf-8"
                "css"         -> "text/css; charset=utf-8"
                "json"        -> "application/json; charset=utf-8"
                "txt", "log", "md", "py", "kt", "java", "yaml", "yml", "ini", "csv", "tsv" -> "text/plain; charset=utf-8"
                "png"         -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif"         -> "image/gif"
                "webp"        -> "image/webp"
                "bmp"         -> "image/bmp"
                "svg"         -> "image/svg+xml"
                "mp4"         -> "video/mp4"
                "webm"        -> "video/webm"
                "mkv"         -> "video/x-matroska"
                "mov"         -> "video/quicktime"
                "mp3"         -> "audio/mpeg"
                "wav"         -> "audio/wav"
                "ogg"         -> "audio/ogg"
                "flac"        -> "audio/flac"
                "pdf"         -> "application/pdf"
                else          -> "application/octet-stream"
            }
        }
    }
}
