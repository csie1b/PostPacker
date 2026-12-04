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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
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
                val isVideo = media.type == MediaType.VIDEO
                val ext = if (isVideo) "mp4" else "jpg"
                val mimeType = if (isVideo) "video/mp4" else "image/jpeg"
                val safeAuthor = post.author.replace(Regex("[^a-zA-Z0-9_]"), "_").take(15).ifBlank { "post" }
                val fileName = "PostPacker_${safeAuthor}_${System.currentTimeMillis()}_${index + 1}.$ext"

                onProgress(index + 1, total, "正在儲存至相簿 (${index + 1}/$total)")

                val uri = insertMediaEntry(fileName, mimeType, isVideo)
                if (uri != null) {
                    val result = downloadToUri(media.url, uri)
                    if (result.isSuccess) {
                        markMediaReady(uri)
                        savedCount++
                    } else {
                        lastError = result.exceptionOrNull()?.message
                        // Clean up empty pending entry on failure
                        try {
                            context.contentResolver.delete(uri, null, null)
                        } catch (_: Exception) {}
                    }
                } else {
                    lastError = "無法在相簿建立檔案項目"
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

    private fun insertMediaEntry(fileName: String, mimeType: String, isVideo: Boolean): Uri? {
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

        return resolver.insert(collectionUri, contentValues)
    }

    private fun markMediaReady(uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, contentValues, null, null)
        }
    }

    private fun downloadToUri(url: String, uri: Uri): Result<Long> {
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
                val outStream: OutputStream = context.contentResolver.openOutputStream(uri)
                    ?: return Result.failure(Exception("無法開啟相簿檔案寫入串流"))
                val bytesCopied = inStream.use { input ->
                    outStream.use { output ->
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
