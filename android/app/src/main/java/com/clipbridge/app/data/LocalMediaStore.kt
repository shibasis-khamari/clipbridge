package com.clipbridge.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Local file-backed store for synced image blobs under `filesDir/media/<media_id>.<ext>`.
 * Enforces strict media ID validation, SHA-256 verification, atomic `.tmp` -> rename writes,
 * 15 MB per-image ceiling, and age/size pruning that exempts pinned media IDs.
 */
class LocalMediaStore(
    val mediaDir: File,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val gate = Any()
    private val _mediaRevision = MutableStateFlow(0L)
    val mediaRevision: StateFlow<Long> = _mediaRevision.asStateFlow()

    init {
        if (!mediaDir.exists()) {
            mediaDir.mkdirs()
        }
    }

    /**
     * Atomically writes image bytes to `mediaDir/<mediaId>.<ext>`.
     * Verifies [expectedHash] (lowercase SHA-256 hex) when supplied.
     * Returns the saved [File] and its computed lowercase SHA-256 hex.
     */
    fun save(
        mediaId: String,
        mimeType: String,
        bytes: ByteArray,
        expectedHash: String? = null
    ): Pair<File, String> {
        require(validateMediaId(mediaId)) { "Invalid mediaId: '$mediaId'." }
        val ext = extensionForMimeType(mimeType)
            ?: throw IllegalArgumentException("Unsupported image mimeType: '$mimeType'.")
        require(bytes.isNotEmpty()) { "Image bytes must not be empty." }
        require(bytes.size <= MAX_IMAGE_BYTES) {
            "Image exceeds max allowed size of $MAX_IMAGE_BYTES bytes (got ${bytes.size})."
        }

        val actualHash = sha256Hex(bytes)
        if (!expectedHash.isNullOrBlank() && !actualHash.equals(expectedHash, ignoreCase = false)) {
            throw IllegalArgumentException(
                "SHA-256 mismatch for mediaId '$mediaId': expected=$expectedHash actual=$actualHash"
            )
        }

        synchronized(gate) {
            if (!mediaDir.exists()) {
                mediaDir.mkdirs()
            }
            val target = File(mediaDir, "$mediaId.$ext")
            val temp = File(mediaDir, "$mediaId.$ext.tmp")

            try {
                FileOutputStream(temp).use { fos ->
                    fos.write(bytes)
                    fos.fd.sync()
                }
                if (!temp.renameTo(target)) {
                    // Fallback delete+rename (needed on Windows tests when overwriting existing target)
                    // or copy+delete across filesystem boundaries.
                    if (target.exists() && !target.delete()) {
                        throw IllegalStateException("Failed to replace existing media file '${target.name}'.")
                    }
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                }
                // Remove any prior file for the same mediaId with a different extension.
                for (otherExt in SUPPORTED_EXTENSIONS) {
                    if (otherExt != ext) {
                        val stale = File(mediaDir, "$mediaId.$otherExt")
                        if (stale.exists()) {
                            stale.delete()
                        }
                    }
                }
                target.setLastModified(clockMs())
            } catch (ex: Exception) {
                if (temp.exists()) {
                    temp.delete()
                }
                throw ex
            }
            _mediaRevision.update { it + 1L }
            return target to actualHash
        }
    }

    /**
     * Resolves an existing media file for [mediaId] across supported image extensions.
     */
    fun getFile(mediaId: String): File? {
        if (!validateMediaId(mediaId)) {
            return null
        }
        synchronized(gate) {
            for (ext in SUPPORTED_EXTENSIONS) {
                val candidate = File(mediaDir, "$mediaId.$ext")
                if (candidate.exists() && candidate.isFile) {
                    return candidate
                }
            }
            return null
        }
    }

    /**
     * Reads raw bytes for [mediaId], enforcing the 15 MB ceiling. Returns null if missing.
     */
    fun readBytes(mediaId: String): ByteArray? {
        val file = getFile(mediaId) ?: return null
        synchronized(gate) {
            if (!file.exists()) {
                return null
            }
            val length = file.length()
            if (length <= 0L || length > MAX_IMAGE_BYTES) {
                return null
            }
            return file.readBytes()
        }
    }

    /**
     * Deletes any file stored for [mediaId]. Returns true if at least one file was deleted.
     */
    fun delete(mediaId: String): Boolean {
        if (!validateMediaId(mediaId)) {
            return false
        }
        synchronized(gate) {
            var deleted = false
            for (ext in SUPPORTED_EXTENSIONS) {
                val candidate = File(mediaDir, "$mediaId.$ext")
                if (candidate.exists() && candidate.delete()) {
                    deleted = true
                }
            }
            if (deleted) {
                _mediaRevision.update { it + 1L }
            }
            return deleted
        }
    }

    /**
     * Removes unreferenced media files not present in [referencedMediaIds] or [protectedMediaIds]
     * whose age is at least [graceMs] (default 10 minutes so in-flight uploads are not deleted).
     */
    fun deleteUnreferenced(
        referencedMediaIds: Set<String>,
        nowMs: Long = clockMs(),
        graceMs: Long = ORPHAN_GRACE_MS,
        protectedMediaIds: Set<String> = emptySet()
    ): Int {
        require(graceMs >= 0L) { "graceMs must be non-negative." }
        synchronized(gate) {
            val files = mediaDir.listFiles() ?: return 0
            var removed = 0
            for (file in files) {
                if (!file.isFile || file.name.endsWith(".tmp")) {
                    continue
                }
                val id = mediaIdFromFileName(file.name) ?: continue
                if (id in referencedMediaIds || id in protectedMediaIds) {
                    continue
                }
                if (nowMs - file.lastModified() < graceMs) {
                    continue
                }
                if (file.delete()) {
                    removed++
                }
            }
            if (removed > 0) {
                _mediaRevision.update { it + 1L }
            }
            return removed
        }
    }

    /**
     * Prunes non-pinned image files older than [maxAgeDays] OR pushing total non-pinned
     * cache size above [maxBytes] (oldest first). Media IDs in [protectedMediaIds] are exempt.
     */
    fun prune(
        nowMs: Long = clockMs(),
        protectedMediaIds: Set<String> = emptySet(),
        maxBytes: Long = DEFAULT_MAX_CACHE_BYTES,
        maxAgeDays: Long = DEFAULT_MAX_AGE_DAYS
    ): Int {
        require(maxBytes >= 0L) { "maxBytes must be non-negative." }
        require(maxAgeDays >= 0L) { "maxAgeDays must be non-negative." }

        synchronized(gate) {
            val files = mediaDir.listFiles() ?: return 0
            var removed = 0

            val cutoffMs = if (maxAgeDays <= Long.MAX_VALUE / MILLIS_PER_DAY) {
                val ageMs = maxAgeDays * MILLIS_PER_DAY
                if (nowMs >= Long.MIN_VALUE + ageMs) nowMs - ageMs else Long.MIN_VALUE
            } else {
                Long.MIN_VALUE
            }

            val nonPinned = ArrayList<File>()
            for (file in files) {
                if (!file.isFile) continue
                if (file.name.endsWith(".tmp")) {
                    if (nowMs - file.lastModified() > TEMP_FILE_TTL_MS && file.delete()) {
                        removed++
                    }
                    continue
                }
                val id = mediaIdFromFileName(file.name) ?: continue
                if (id in protectedMediaIds) {
                    continue
                }
                if (file.lastModified() < cutoffMs) {
                    if (file.delete()) {
                        removed++
                    }
                } else {
                    nonPinned.add(file)
                }
            }

            var totalBytes = nonPinned.sumOf { it.length() }
            if (totalBytes > maxBytes) {
                // Oldest first.
                nonPinned.sortWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
                for (file in nonPinned) {
                    if (totalBytes <= maxBytes) break
                    val len = file.length()
                    if (file.delete()) {
                        totalBytes -= len
                        removed++
                    }
                }
            }

            if (removed > 0) {
                _mediaRevision.update { it + 1L }
            }
            return removed
        }
    }

    companion object {
        const val MAX_IMAGE_BYTES: Int = 15 * 1024 * 1024
        const val DEFAULT_MAX_CACHE_BYTES: Long = 200L * 1024L * 1024L
        const val DEFAULT_MAX_AGE_DAYS: Long = 30L
        const val ORPHAN_GRACE_MS: Long = 600_000L
        private const val MILLIS_PER_DAY: Long = 86_400_000L
        private const val TEMP_FILE_TTL_MS: Long = 60L * 60L * 1_000L

        private val MEDIA_ID_REGEX = Regex("^[a-fA-F0-9-]{8,64}$")
        private val SUPPORTED_EXTENSIONS = listOf("png", "jpg", "webp")
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        @Volatile
        private var sharedInstance: LocalMediaStore? = null

        /**
         * Returns the process-wide shared [LocalMediaStore] instance so [com.clipbridge.app.service.ClipBridgeService]
         * and the Compose UI observe the same `mediaRevision` updates.
         */
        fun getInstance(context: Context): LocalMediaStore {
            val existing = sharedInstance
            if (existing != null) {
                return existing
            }
            return synchronized(this) {
                sharedInstance ?: LocalMediaStore(
                    File((context.applicationContext ?: context).filesDir, "media")
                ).also { sharedInstance = it }
            }
        }

        fun validateMediaId(mediaId: String): Boolean = MEDIA_ID_REGEX.matches(mediaId)

        fun extensionForMimeType(mimeType: String): String? = when (normalizeMimeType(mimeType)) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            else -> null
        }

        fun normalizeMimeType(mimeType: String?): String? {
            val core = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return null
            return when (core) {
                "image/png" -> "image/png"
                "image/jpeg" -> "image/jpeg"
                "image/webp" -> "image/webp"
                else -> null
            }
        }

        fun mimeTypeForExtension(ext: String): String? = when (ext.lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> null
        }

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val chars = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[v ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }

        private fun mediaIdFromFileName(name: String): String? {
            val dot = name.lastIndexOf('.')
            if (dot <= 0) return null
            val ext = name.substring(dot + 1).lowercase()
            if (ext !in SUPPORTED_EXTENSIONS) return null
            val id = name.substring(0, dot)
            return if (validateMediaId(id)) id else null
        }
    }
}
