/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

sealed class ICloudAlbumSyncResult {
  data class Success(val photoCount: Int, val downloadedCount: Int) : ICloudAlbumSyncResult()
  data class Failure(val reason: String) : ICloudAlbumSyncResult()
}

private data class ICloudAlbumConfig(val token: String, val publicUrl: String, val updatedAtMs: Long)

private data class RemoteICloudPhoto(
    val photoGuid: String,
    val checksum: String,
    val displayName: String,
    val fileSize: Long,
)

private class ICloudHostRedirect(val host: String) : Exception("iCloud shared-stream host redirect")

suspend fun configureICloudSharedAlbum(
    context: Context,
    albumUrl: String,
): ICloudAlbumSyncResult =
    withContext(Dispatchers.IO) {
      val token =
          parseICloudSharedAlbumToken(albumUrl)
              ?: return@withContext ICloudAlbumSyncResult.Failure(
                  "Paste a public iCloud Shared Album URL."
              )

      val normalizedUrl = "https://www.icloud.com/sharedalbum/#$token"
      writeICloudAlbumConfig(context, ICloudAlbumConfig(token, normalizedUrl, System.currentTimeMillis()))
      syncConfiguredICloudSharedAlbum(context)
    }

suspend fun syncConfiguredICloudSharedAlbum(context: Context): ICloudAlbumSyncResult =
    withContext(Dispatchers.IO) {
      val config =
          readICloudAlbumConfig(context)
              ?: return@withContext ICloudAlbumSyncResult.Failure(
                  "No iCloud Shared Album URL is configured."
              )
      runCatching { syncICloudSharedAlbumBlocking(context, config) }
          .getOrElse { error ->
            Log.w(TAG, "iCloud Shared Album sync failed: ${error.javaClass.simpleName}: ${error.message}", error)
            ICloudAlbumSyncResult.Failure(syncFailureMessage(error))
          }
    }

suspend fun loadCachedICloudPhotos(context: Context): List<PhotoItem.ICloudCached> =
    withContext(Dispatchers.IO) { loadCachedICloudPhotosBlocking(context) }

private fun syncICloudSharedAlbumBlocking(
    context: Context,
    config: ICloudAlbumConfig,
): ICloudAlbumSyncResult {
  Log.i(TAG, "Starting iCloud Shared Album sync.")
  var streamHost = DEFAULT_ICLOUD_STREAM_HOST
  val stream =
      try {
        postICloudJson(streamHost, config.token, "webstream", """{"streamCtag":null}""")
      } catch (redirect: ICloudHostRedirect) {
        streamHost = redirect.host
        Log.i(TAG, "Following iCloud shared-stream host redirect.")
        postICloudJson(streamHost, config.token, "webstream", """{"streamCtag":null}""")
      }

  val remotePhotos = parseRemotePhotos(stream)
  Log.i(TAG, "Parsed ${remotePhotos.size} iCloud shared album photos.")
  if (remotePhotos.isEmpty()) {
    return ICloudAlbumSyncResult.Failure("No supported photos were found in that shared album.")
  }

  val assetUrls = fetchAssetUrls(streamHost, config.token, remotePhotos)
  Log.i(TAG, "Resolved ${assetUrls.size} iCloud asset URLs.")
  val existing = loadCachedICloudPhotosBlocking(context).associateBy { it.checksum }
  val updatedPhotos = mutableListOf<PhotoItem.ICloudCached>()
  var downloadedCount = 0

  remotePhotos.take(MAX_ICLOUD_CACHED_PHOTOS).forEach { remotePhoto ->
    val existingPhoto = existing[remotePhoto.checksum]
    if (existingPhoto != null && File(iCloudPhotosDirectory(context), existingPhoto.fileName).exists()) {
      updatedPhotos += existingPhoto
      return@forEach
    }

    val assetUrl = assetUrls[remotePhoto.checksum] ?: return@forEach
    val bytes = downloadICloudAsset(assetUrl) ?: return@forEach
    val safeChecksum = sanitizeChecksum(remotePhoto.checksum)
    val outputFile = File(iCloudPhotosDirectory(context), "icloud-$safeChecksum.jpg")
    val tempFile = File(iCloudPhotosDirectory(context), "icloud-$safeChecksum.tmp")
    val storedPhoto = writeValidatedPhotoJpeg(bytes, tempFile) ?: return@forEach
    if (!tempFile.renameTo(outputFile)) {
      tempFile.delete()
      return@forEach
    }

    updatedPhotos +=
        PhotoItem.ICloudCached(
            id = "icloud:${remotePhoto.checksum}",
            displayName = remotePhoto.displayName,
            fileName = outputFile.name,
            photoGuid = remotePhoto.photoGuid,
            checksum = remotePhoto.checksum,
            createdAtMs = System.currentTimeMillis(),
            width = storedPhoto.width,
            height = storedPhoto.height,
        )
    downloadedCount += 1
  }

  writeCachedICloudPhotosBlocking(context, updatedPhotos)
  deleteStaleICloudCacheFiles(context, updatedPhotos.map { it.fileName }.toSet())
  Log.i(TAG, "Finished iCloud sync with ${updatedPhotos.size} cached photos, $downloadedCount newly downloaded.")

  return ICloudAlbumSyncResult.Success(photoCount = updatedPhotos.size, downloadedCount = downloadedCount)
}

private fun fetchAssetUrls(
    host: String,
    token: String,
    photos: List<RemoteICloudPhoto>,
): Map<String, String> {
  val request = JSONObject().put("photoGuids", JSONArray(photos.map { it.photoGuid })).toString()
  val response = postICloudJson(host, token, "webasseturls", request)
  val items = response.optJSONObject("items") ?: return emptyMap()
  val urls = mutableMapOf<String, String>()
  items.keys().forEach { checksum ->
    val item = items.optJSONObject(checksum) ?: return@forEach
    val location = item.optString("url_location")
    val path = item.optString("url_path")
    val url = "https://$location$path"
    if (isAllowedICloudAssetUrl(url)) {
      urls[checksum] = url
    }
  }
  return urls
}

private fun parseRemotePhotos(stream: JSONObject): List<RemoteICloudPhoto> {
  val photos = stream.opt("photos")
  if (photos == null) {
    Log.w(TAG, "iCloud webstream response did not include photos. ${jsonObjectShape(stream)}")
    return emptyList()
  }

  val result = mutableListOf<RemoteICloudPhoto>()
  when (photos) {
    is JSONArray -> {
      for (index in 0 until photos.length()) {
        parseRemotePhoto(photos.optJSONObject(index), fallbackPhotoGuid = "")?.let(result::add)
      }
    }
    is JSONObject -> {
      photos.keys().forEach { key ->
        parseRemotePhoto(photos.optJSONObject(key), fallbackPhotoGuid = key)?.let(result::add)
      }
    }
    else -> {
      Log.w(TAG, "iCloud photos field had unsupported type: ${photos.javaClass.simpleName}.")
    }
  }

  if (result.isEmpty()) {
    Log.w(TAG, "iCloud webstream contained no supported photo entries. ${photosShape(photos)}")
  }
  return result
}

private fun parseRemotePhoto(photo: JSONObject?, fallbackPhotoGuid: String): RemoteICloudPhoto? {
  if (photo == null) {
    return null
  }
  val photoGuid =
      photo.optString("photoGuid")
          .ifBlank { photo.optString("photoGUID") }
          .ifBlank { photo.optString("guid") }
          .ifBlank { fallbackPhotoGuid }
  if (photoGuid.isBlank()) {
    return null
  }

  val derivative = largestPhotoDerivative(photo.opt("derivatives")) ?: return null
  return RemoteICloudPhoto(
      photoGuid = photoGuid,
      checksum = derivative.first,
      displayName =
          photo.optString("filename")
              .ifBlank { photo.optString("fileName") }
              .ifBlank { photo.optString("caption") }
              .ifBlank { "iCloud photo" },
      fileSize = derivative.second,
  )
}

private fun largestPhotoDerivative(derivatives: Any?): Pair<String, Long>? {
  var selectedChecksum = ""
  var selectedSize = 0L

  fun consider(derivative: JSONObject?) {
    if (derivative == null) {
      return
    }
    val checksum =
        derivative.optString("checksum")
            .ifBlank { derivative.optString("fileChecksum") }
            .ifBlank { derivative.optString("assetChecksum") }
    val fileSize = derivative.optLongFlexible("fileSize", "filesize", "size")
    if (checksum.isBlank() || fileSize <= 0L || fileSize > MAX_ICLOUD_PHOTO_BYTES) {
      return
    }
    if (fileSize > selectedSize) {
      selectedChecksum = checksum
      selectedSize = fileSize
    }
  }

  when (derivatives) {
    is JSONArray -> {
      for (index in 0 until derivatives.length()) {
        consider(derivatives.optJSONObject(index))
      }
    }
    is JSONObject -> {
      derivatives.keys().forEach { key -> consider(derivatives.optJSONObject(key)) }
    }
  }

  return selectedChecksum.takeIf { it.isNotBlank() }?.let { it to selectedSize }
}

private fun JSONObject.optLongFlexible(vararg names: String): Long {
  names.forEach { name ->
    when (val value = opt(name)) {
      is Number -> return value.toLong()
      is String -> value.toLongOrNull()?.let { return it }
    }
  }
  return 0L
}

private fun photosShape(photos: Any): String =
    when (photos) {
      is JSONArray -> {
        val firstPhoto = (0 until photos.length()).firstNotNullOfOrNull { photos.optJSONObject(it) }
        "photos=array count=${photos.length()} first=${firstPhoto?.let(::jsonObjectShape) ?: "none"}"
      }
      is JSONObject -> {
        val firstPhoto =
            photos.keys().asSequence().firstNotNullOfOrNull { key -> photos.optJSONObject(key) }
        "photos=object count=${photos.length()} first=${firstPhoto?.let(::jsonObjectShape) ?: "none"}"
      }
      else -> "photos=${photos.javaClass.simpleName}"
    }

private fun jsonObjectShape(json: JSONObject): String {
  val keys = json.keys().asSequence().take(24).toList()
  val fields =
      keys.joinToString(", ") { key ->
        val value = json.opt(key)
        "$key:${value?.javaClass?.simpleName ?: "null"}"
      }
  val suffix = if (json.length() > keys.size) ", ..." else ""
  return "keys=[$fields$suffix]"
}

private fun postICloudJson(host: String, token: String, endpoint: String, body: String): JSONObject {
  val normalizedHost = normalizeICloudStreamHost(host)
  require(isAllowedICloudStreamHost(normalizedHost)) { "Unexpected iCloud host" }
  val url = URL("https://$normalizedHost/$token/sharedstreams/$endpoint")
  val connection = (url.openConnection() as HttpURLConnection)
  connection.requestMethod = "POST"
  connection.connectTimeout = ICLOUD_CONNECT_TIMEOUT_MS
  connection.readTimeout = ICLOUD_READ_TIMEOUT_MS
  connection.doOutput = true
  connection.setRequestProperty("Content-Type", "application/json")
  connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
  val status = connection.responseCode
  if (status == ICLOUD_HOST_REDIRECT_STATUS) {
    val redirectBody = readResponseBody(connection).take(512)
    val redirectedHost =
        redirectedICloudHost(connection.headerFields)
            ?: redirectedICloudHostFromLocation(connection.headerFields)
            ?: redirectedICloudHostFromBody(redirectBody)
    val normalizedRedirectHost = normalizeICloudStreamHost(redirectedHost.orEmpty())
    if (isAllowedICloudStreamHost(normalizedRedirectHost)) {
      throw ICloudHostRedirect(normalizedRedirectHost)
    }
    val headerNames = connection.headerFields.keys.filterNotNull().joinToString(", ").ifBlank { "none" }
    Log.w(TAG, "iCloud HTTP 330 stream host was invalid: ${redactedHostForLog(redirectedHost)}. Headers: $headerNames")
    throw IllegalStateException("iCloud returned HTTP 330 without a valid stream host.")
  }
  if (status !in 200..299) {
    val errorBody = readResponseBody(connection).take(160)
    throw IllegalStateException("iCloud $endpoint request failed with HTTP $status: $errorBody")
  }
  return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
}

private fun redirectedICloudHost(headers: Map<String?, List<String>>): String? {
  val values =
      headers.entries.firstOrNull { (name, _) ->
        name.equals("X-Apple-MMe-Host", ignoreCase = true)
      }?.value
  return values?.firstOrNull()?.let(::normalizeICloudStreamHost)?.takeIf(::isAllowedICloudStreamHost)
}

private fun redirectedICloudHostFromLocation(headers: Map<String?, List<String>>): String? {
  val location =
      headers.entries
          .firstOrNull { (name, _) -> name.equals("Location", ignoreCase = true) }
          ?.value
          ?.firstOrNull()
          .orEmpty()
  val host = runCatching { Uri.parse(location).host.orEmpty() }.getOrDefault("")
  return host.takeIf(::isAllowedICloudStreamHost)
}

private fun redirectedICloudHostFromBody(body: String): String? {
  val jsonHost =
      runCatching {
            val json = JSONObject(body)
            json.optString("X-Apple-MMe-Host")
                .ifBlank { json.optString("x-apple-mme-host") }
                .ifBlank { json.optString("host") }
          }
          .getOrDefault("")
  val normalizedJsonHost = normalizeICloudStreamHost(jsonHost)
  if (isAllowedICloudStreamHost(normalizedJsonHost)) {
    return normalizedJsonHost
  }
  return Regex("p\\d+-sharedstreams\\.icloud\\.com").find(body)?.value
}

private fun readResponseBody(connection: HttpURLConnection): String {
  val stream = connection.errorStream ?: runCatching { connection.inputStream }.getOrNull()
  return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
}

private fun downloadICloudAsset(url: String): ByteArray? {
  if (!isAllowedICloudAssetUrl(url)) {
    return null
  }
  val connection = (URL(url).openConnection() as HttpURLConnection)
  connection.connectTimeout = ICLOUD_CONNECT_TIMEOUT_MS
  connection.readTimeout = ICLOUD_READ_TIMEOUT_MS
  connection.instanceFollowRedirects = false
  val contentLength = connection.contentLengthLong
  if (contentLength > MAX_ICLOUD_PHOTO_BYTES) {
    return null
  }
  if (connection.responseCode !in 200..299) {
    return null
  }

  val output = java.io.ByteArrayOutputStream()
  connection.inputStream.use { input ->
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
      val read = input.read(buffer)
      if (read == -1) {
        break
      }
      total += read
      if (total > MAX_ICLOUD_PHOTO_BYTES) {
        return null
      }
      output.write(buffer, 0, read)
    }
  }
  return output.toByteArray()
}

private fun syncFailureMessage(error: Throwable): String =
    when (error) {
      is UnknownHostException -> "Could not reach iCloud. Check Portal Wi-Fi and internet access."
      is SocketTimeoutException -> "Timed out contacting iCloud. Try again from a stable network."
      is SSLException -> "Could not establish a secure connection to iCloud on this Portal."
      is ICloudHostRedirect -> "iCloud redirected the shared album request more than once."
      is org.json.JSONException -> "iCloud returned an unexpected album response."
      is IllegalStateException -> error.message?.takeIf { it.isNotBlank() } ?: "iCloud rejected the shared album request."
      else -> "Could not sync that shared album: ${error.javaClass.simpleName}."
    }

private fun parseICloudSharedAlbumToken(albumUrl: String): String? {
  val uri = runCatching { Uri.parse(albumUrl.trim()) }.getOrNull() ?: return null
  val scheme = uri.scheme?.lowercase(Locale.US)
  val host = uri.host?.lowercase(Locale.US)
  if (scheme != "https" || host !in setOf("icloud.com", "www.icloud.com")) {
    return null
  }
  if (!uri.path.orEmpty().contains("sharedalbum")) {
    return null
  }
  return uri.fragment?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{8,}")) }
}

private fun isAllowedICloudStreamHost(host: String): Boolean =
    host.matches(Regex("p\\d+-sharedstreams\\.icloud\\.com"))

private fun normalizeICloudStreamHost(host: String): String {
  val trimmed = host.trim().lowercase(Locale.US)
  val uriHost =
      if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        runCatching { Uri.parse(trimmed).host.orEmpty() }.getOrDefault("")
      } else {
        trimmed
      }
  return uriHost.substringBefore(':')
}

private fun redactedHostForLog(host: String?): String =
    normalizeICloudStreamHost(host.orEmpty()).ifBlank { "blank" }

private fun isAllowedICloudAssetUrl(url: String): Boolean {
  val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
  val scheme = uri.scheme?.lowercase(Locale.US)
  val host = uri.host?.lowercase(Locale.US).orEmpty()
  return scheme == "https" &&
      (host == "icloud-content.com" ||
          host.endsWith(".icloud-content.com") ||
          host == "icloud.com" ||
          host.endsWith(".icloud.com"))
}

private fun readICloudAlbumConfig(context: Context): ICloudAlbumConfig? {
  return ICloudSettingsDatabase(context).use { database ->
    database.readableDatabase
        .query(
            ICLOUD_SOURCE_TABLE,
            arrayOf(COLUMN_TOKEN, COLUMN_PUBLIC_URL, COLUMN_UPDATED_AT_MS),
            "$COLUMN_ID = ?",
            arrayOf(ICLOUD_SOURCE_ROW_ID),
            null,
            null,
            null,
            "1",
        )
        .use { cursor ->
          if (!cursor.moveToFirst()) {
            null
          } else {
            ICloudAlbumConfig(
                token = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_TOKEN)),
                publicUrl = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_PUBLIC_URL)),
                updatedAtMs = cursor.getLong(cursor.getColumnIndexOrThrow(COLUMN_UPDATED_AT_MS)),
            )
          }
        }
  }
}

private fun writeICloudAlbumConfig(context: Context, config: ICloudAlbumConfig) {
  ICloudSettingsDatabase(context).use { database ->
    val values =
        ContentValues().apply {
          put(COLUMN_ID, ICLOUD_SOURCE_ROW_ID)
          put(COLUMN_TOKEN, config.token)
          put(COLUMN_PUBLIC_URL, config.publicUrl)
          put(COLUMN_UPDATED_AT_MS, config.updatedAtMs)
        }
    database.writableDatabase.insertWithOnConflict(
        ICLOUD_SOURCE_TABLE,
        null,
        values,
        SQLiteDatabase.CONFLICT_REPLACE,
    )
  }
}

private fun loadCachedICloudPhotosBlocking(context: Context): List<PhotoItem.ICloudCached> {
  val metadataFile = iCloudMetadataFile(context)
  if (!metadataFile.exists()) {
    return emptyList()
  }
  return runCatching {
        val jsonArray = JSONArray(metadataFile.readText())
        buildList {
          for (index in 0 until jsonArray.length()) {
            val item = jsonArray.getJSONObject(index)
            val photo =
                PhotoItem.ICloudCached(
                    id = item.getString("id"),
                    displayName = item.optString("displayName", "iCloud photo"),
                    fileName = item.getString("fileName"),
                    photoGuid = item.optString("photoGuid"),
                    checksum = item.getString("checksum"),
                    createdAtMs = item.optLong("createdAtMs", 0L),
                    width = item.optInt("width", 0),
                    height = item.optInt("height", 0),
                )
            if (File(iCloudPhotosDirectory(context), photo.fileName).exists()) {
              add(photo)
            }
          }
        }
      }
      .getOrDefault(emptyList())
      .sortedBy { it.createdAtMs }
}

private fun writeCachedICloudPhotosBlocking(context: Context, photos: List<PhotoItem.ICloudCached>) {
  val jsonArray = JSONArray()
  photos.forEach { photo ->
    jsonArray.put(
        JSONObject()
            .put("id", photo.id)
            .put("displayName", photo.displayName)
            .put("fileName", photo.fileName)
            .put("photoGuid", photo.photoGuid)
            .put("checksum", photo.checksum)
            .put("createdAtMs", photo.createdAtMs)
            .put("width", photo.width)
            .put("height", photo.height)
    )
  }
  iCloudMetadataFile(context).writeText(jsonArray.toString())
}

private fun deleteStaleICloudCacheFiles(context: Context, activeFileNames: Set<String>) {
  iCloudPhotosDirectory(context).listFiles().orEmpty().forEach { file ->
    if (file.isFile && file.name !in activeFileNames && file.name != ICLOUD_METADATA_FILE) {
      file.delete()
    }
  }
}

private fun iCloudMetadataFile(context: Context): File =
    File(iCloudPhotosDirectory(context), ICLOUD_METADATA_FILE)

private class ICloudSettingsDatabase(context: Context) :
    SQLiteOpenHelper(context, ICLOUD_SETTINGS_DATABASE, null, ICLOUD_SETTINGS_DATABASE_VERSION) {
  override fun onCreate(db: SQLiteDatabase) {
    db.execSQL(
        """
        CREATE TABLE $ICLOUD_SOURCE_TABLE (
          $COLUMN_ID TEXT PRIMARY KEY,
          $COLUMN_TOKEN TEXT NOT NULL,
          $COLUMN_PUBLIC_URL TEXT NOT NULL,
          $COLUMN_UPDATED_AT_MS INTEGER NOT NULL
        )
        """
            .trimIndent()
    )
  }

  override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}

private fun sanitizeChecksum(checksum: String): String {
  val sanitized = checksum.replace(Regex("[^A-Za-z0-9_-]"), "").take(48)
  if (sanitized.isNotBlank()) {
    return sanitized
  }
  val digest = MessageDigest.getInstance("SHA-256").digest(checksum.toByteArray(Charsets.UTF_8))
  return digest.joinToString("") { "%02x".format(it) }.take(32)
}

private const val ICLOUD_METADATA_FILE = "photos.json"
private const val TAG = "ICloudSharedAlbum"
private const val DEFAULT_ICLOUD_STREAM_HOST = "p23-sharedstreams.icloud.com"
private const val ICLOUD_HOST_REDIRECT_STATUS = 330
private const val ICLOUD_SETTINGS_DATABASE = "icloud_settings.db"
private const val ICLOUD_SETTINGS_DATABASE_VERSION = 1
private const val ICLOUD_SOURCE_TABLE = "icloud_album_source"
private const val ICLOUD_SOURCE_ROW_ID = "primary"
private const val COLUMN_ID = "id"
private const val COLUMN_TOKEN = "token"
private const val COLUMN_PUBLIC_URL = "public_url"
private const val COLUMN_UPDATED_AT_MS = "updated_at_ms"
private const val MAX_ICLOUD_CACHED_PHOTOS = 500
private const val MAX_ICLOUD_PHOTO_BYTES = 12L * 1024L * 1024L
private const val ICLOUD_CONNECT_TIMEOUT_MS = 10_000
private const val ICLOUD_READ_TIMEOUT_MS = 30_000
