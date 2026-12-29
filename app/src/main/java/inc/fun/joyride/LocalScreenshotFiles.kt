package inc.`fun`.joyride

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import java.io.File

internal object LocalScreenshotFiles {
    const val FOLDER = "joyride-local-screenshots"
    private const val MAX_AGE_MS = 60 * 60 * 1000L
    private fun directory(c: Context) = File(c.cacheDir, FOLDER)

    fun file(c: Context, id: String?): File? {
        if (!validLocalCaptureId(id)) return null
        return File(directory(c), "$id.png").takeIf { it.isFile && it.length() > 0L &&
            System.currentTimeMillis() - it.lastModified() in 0..MAX_AGE_MS }
    }
    fun latest(c: Context): String? = directory(c).listFiles()?.filter {
        it.name.endsWith(".png") && file(c, it.name.removeSuffix(".png")) != null
    }?.maxByOrNull { it.lastModified() }?.name?.removeSuffix(".png")

    fun write(c: Context, id: String, bitmap: Bitmap): Boolean {
        if (!validLocalCaptureId(id)) return false
        val dir = directory(c)
        if (!dir.exists() && !dir.mkdirs()) return false
        val pending = File(dir, "$id.pending")
        val target = File(dir, "$id.png")
        return try {
            if (target.exists()) return false
            val encoded = pending.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            encoded && pending.length() > 0L && pending.renameTo(target)
        } finally {
            pending.delete()
        }
    }
    fun discard(c: Context, id: String) {
        if (validLocalCaptureId(id)) {
            File(directory(c), "$id.png").delete()
            File(directory(c), "$id.pending").delete()
        }
    }
    /** Only temporary app-private previews expire; user-saved Photos are never removed. */
    fun discardExpired(c: Context) {
        val now = System.currentTimeMillis()
        directory(c).listFiles()?.forEach { f ->
            val id = f.name.substringBeforeLast('.')
            if (validLocalCaptureId(id) && f.name.substringAfterLast('.') in setOf("png", "pending") &&
                now - f.lastModified() > MAX_AGE_MS) f.delete()
        }
    }
    fun saveToPhotos(c: Context, source: File): Uri? {
        val resolver = c.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Joyride-${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Joyride")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        var done = false
        try {
            val output = resolver.openOutputStream(uri, "w") ?: return null
            output.use { out -> source.inputStream().use { it.copyTo(out) } }
            done = resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1
            return uri.takeIf { done }
        } finally { if (!done) runCatching { resolver.delete(uri, null, null) } }
    }
}
