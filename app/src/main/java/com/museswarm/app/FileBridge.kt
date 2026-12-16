package com.museswarm.app

import android.content.Context
import android.net.Uri
import android.util.Base64
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object FileBridge {
    private lateinit var exchangeDir: File
    val pendingMainUploads = CopyOnWriteArrayList<Uri>()
    val workerPayloads = ConcurrentHashMap<String, String>()
    val logs = CopyOnWriteArrayList<String>()

    fun init(context: Context) {
        exchangeDir = File(context.filesDir, "swarm_exchange").apply { mkdirs() }
    }

    fun log(msg: String) {
        val line = "[${System.currentTimeMillis() % 100000}] $msg"
        logs.add(0, line)
        if (logs.size > 150) logs.removeAt(logs.lastIndex)
    }

    fun saveTextFile(fileName: String, content: String): File {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val file = File(exchangeDir, safeName)
        file.writeText(content, Charsets.UTF_8)
        log("Saved file: $safeName (${content.length} chars)")
        return file
    }

    fun saveBinaryBase64(fileName: String, base64Data: String): File {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val cleanB64 = base64Data.substringAfter("base64,", base64Data)
        val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
        val file = File(exchangeDir, safeName)
        file.writeBytes(bytes)
        log("Saved binary: $safeName (${bytes.size} bytes)")
        return file
    }

    fun listFiles(): List<File> {
        if (!::exchangeDir.isInitialized) return emptyList()
        return exchangeDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    fun getFile(name: String): File? {
        if (!::exchangeDir.isInitialized) return null
        val safeName = name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val f = File(exchangeDir, safeName)
        return if (f.exists() && f.isFile) f else null
    }

    fun queueFilesForMainUpload(files: List<File>) {
        pendingMainUploads.clear()
        files.forEach { pendingMainUploads.add(Uri.fromFile(it)) }
        log("Queued ${files.size} files for MAIN_30B auto-attach")
    }
}
