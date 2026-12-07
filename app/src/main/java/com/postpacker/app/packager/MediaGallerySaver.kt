package com.postpacker.app.packager

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.postpacker.app.extractor.CookieHelper
import com.postpacker.app.model.MediaType
import com.postpacker.app.model.PostData
import com.postpacker.app.model.PostMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

class MediaGallerySaver(private val context: Context) {

    private val client = OkHttpClient()

    suspend fun savePostMediaToGallery(
        post: PostData,
        onProgress: (current: Int, total: Int, name: String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        var savedCount = 0
        var lastError: String? = null
        try {
            val total = post.mediaList.size
            post.mediaList.forEachIndexed { index, media ->
                onProgress(index + 1, total, "正在儲存至相簿與下載資料夾 (${index + 1}/$total)")
                val result = saveOneMediaInternal(post, media, index)
                if (result.isSuccess) {
                    savedCount++
                } else {
                    lastError = result.exceptionOrNull()?.message
                }
            }
            if (savedCount > 0) {
                Result.success(savedCount)
            } else {
                Result.failure(Exception(lastError ?: "所有媒體下載失敗，請確認網路連線或重新解析貼文"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun saveSingleMedia(
        post: PostData,
        media: PostMedia,
        index: Int,
        onProgress: (name: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val label = if (media.type == MediaType.VIDEO) "影片" else "圖片"
            onProgress("正在下載第 ${index + 1} 個${label}...")
            saveOneMediaInternal(post, media, index)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun saveOneMediaInternal(post: PostData, media: PostMedia, index: Int): Result<String> {
        val isVideo = media.type == MediaType.VIDEO
        val ext = if (isVideo) "mp4" else "jpg"
        val mimeType = if (isVideo) "video/mp4" else "image/jpeg"
        val safeAuthor = post.author.replace(Regex("[^a-zA-Z0-9_]"), "_").take(15).ifBlank { "post" }
        val fileName = "PostPacker_${safeAuthor}_${System.currentTimeMillis()}_${index + 1}.$ext"

        val tempFile = File(context.cacheDir, "tmp_media_${System.nanoTime()}.$ext")
        return try {
            val downloadResult = downloadToFile(media.url, tempFile)
            if (downloadResult.isFailure) {
                return Result.failure(downloadResult.exceptionOrNull() ?: Exception("下載失敗"))
            }

            // 1. Save to Gallery (Pictures/PostPacker or Movies/PostPacker)
            val gallerySaved = writeFileToGallery(tempFile, fileName, mimeType, isVideo)

            // 2. Also save a copy to Download/PostPacker/Pictures or Download/PostPacker/Movies
            val downloadSaved = writeFileToPublicDownloads(tempFile, fileName, mimeType, isVideo)

            if (gallerySaved || downloadSaved) {
                Result.success(fileName)
            } else {
                Result.failure(Exception("無法寫入媒體檔案至儲存空間"))
            }
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun writeFileToGallery(sourceFile: File, fileName: String, mimeType: String, isVideo: Boolean): Boolean {
        val resolver = context.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val subDir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$subDir/PostPacker")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val collectionUri = if (isVideo) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
        }

        val uri = resolver.insert(collectionUri, contentValues) ?: return false
        return copyFileToMediaStoreUri(sourceFile, uri)
    }

    private fun writeFileToPublicDownloads(sourceFile: File, fileName: String, mimeType: String, isVideo: Boolean): Boolean {
        val subFolder = if (isVideo) "Movies" else "Pictures"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/PostPacker/$subFolder"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                    ?: return false
                copyFileToMediaStoreUri(sourceFile, uri)
            } else {
                val targetDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "PostPacker/$subFolder"
                )
                if (!targetDir.exists()) {
                    targetDir.mkdirs()
                }
                val destFile = File(targetDir, fileName)
                sourceFile.copyTo(destFile, overwrite = true)
                destFile.exists() && destFile.length() > 0L
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun copyFileToMediaStoreUri(sourceFile: File, uri: Uri): Boolean {
        val resolver = context.contentResolver
        return try {
            val outStream: OutputStream = resolver.openOutputStream(uri) ?: run {
                resolver.delete(uri, null, null)
                return false
            }
            val bytesCopied = FileInputStream(sourceFile).use { input ->
                outStream.use { output ->
                    val copied = input.copyTo(output)
                    output.flush()
                    copied
                }
            }
            if (bytesCopied > 0L) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val readyValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(uri, readyValues, null, null)
                }
                true
            } else {
                resolver.delete(uri, null, null)
                false
            }
        } catch (_: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {}
            false
        }
    }

    private fun downloadToFile(url: String, destFile: File): Result<Long> {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
            .header("Referer", if (url.contains("fbcdn") || url.contains("facebook")) "https://www.facebook.com/" else "https://www.instagram.com/")

        val cookie = CookieHelper.getCookies(url)
        if (!cookie.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookie)
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(Exception("下載失敗 (HTTP ${response.code})"))
                }
                val inStream: InputStream = response.body?.byteStream()
                    ?: return Result.failure(Exception("伺服器回傳空白內容"))
                val bytesCopied = inStream.use { input ->
                    FileOutputStream(destFile).use { output ->
                        val copied = input.copyTo(output)
                        output.flush()
                        copied
                    }
                }
                if (bytesCopied > 0L) {
                    Result.success(bytesCopied)
                } else {
                    Result.failure(Exception("下載的檔案大小為 0"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
