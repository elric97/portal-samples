/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import org.json.JSONArray
import org.json.JSONObject

sealed class PhotoItem {
  abstract val id: String
  abstract val displayName: String

  data class Bundled(val fileName: String) : PhotoItem() {
    override val id: String = "asset:$fileName"
    override val displayName: String = fileName
  }

  data class Uploaded(
      override val id: String,
      override val displayName: String,
      val fileName: String,
      val createdAtMs: Long,
      val width: Int,
      val height: Int,
  ) : PhotoItem()

  data class ICloudCached(
      override val id: String,
      override val displayName: String,
      val fileName: String,
      val photoGuid: String,
      val checksum: String,
      val createdAtMs: Long,
      val width: Int,
      val height: Int,
  ) : PhotoItem()
}

sealed class PhotoSaveResult {
  data class Success(val photo: PhotoItem.Uploaded) : PhotoSaveResult()
  data class Failure(val reason: String) : PhotoSaveResult()
}

private val photoStoreLock = Any()

data class StoredPhotoFile(val width: Int, val height: Int)

suspend fun loadPhotoLibrary(context: Context): List<PhotoItem> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
      loadBundledPhotoNames(context).map { PhotoItem.Bundled(it) } +
          loadUploadedPhotos(context) +
          loadCachedICloudPhotos(context)
    }

suspend fun loadPhotoBitmap(context: Context, photo: PhotoItem): ImageBitmap? =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
      when (photo) {
        is PhotoItem.Bundled -> {
          runCatching {
                context.assets.open("$PHOTO_ASSET_DIR/${photo.fileName}").use { input ->
                  decodePhotoBitmap(input.readBytes())?.asImageBitmap()
                }
              }
              .getOrNull()
        }
        is PhotoItem.Uploaded -> {
          val file = File(uploadedPhotosDirectory(context), photo.fileName)
          runCatching { BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() }.getOrNull()
        }
        is PhotoItem.ICloudCached -> {
          val file = File(iCloudPhotosDirectory(context), photo.fileName)
          runCatching { BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() }.getOrNull()
        }
      }
    }

suspend fun saveUploadedPhoto(
    context: Context,
    originalFileName: String,
    bytes: ByteArray,
): PhotoSaveResult =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
      synchronized(photoStoreLock) { saveUploadedPhotoBlocking(context, originalFileName, bytes) }
    }

private fun saveUploadedPhotoBlocking(
    context: Context,
    originalFileName: String,
    bytes: ByteArray,
): PhotoSaveResult {
  if (bytes.isEmpty()) {
    return PhotoSaveResult.Failure("Choose a photo before uploading.")
  }
  if (bytes.size > MAX_UPLOAD_BYTES) {
    return PhotoSaveResult.Failure("Photo is larger than 10 MB.")
  }
  if (!isSupportedPhoto(originalFileName)) {
    return PhotoSaveResult.Failure(SUPPORTED_PHOTOS_MESSAGE)
  }

  val decodedUpload =
      decodeUploadedPhoto(bytes)
          ?: return PhotoSaveResult.Failure("That image could not be decoded.")

  if (!isSupportedMimeType(decodedUpload.mimeType)) {
    decodedUpload.bitmap.recycle()
    return PhotoSaveResult.Failure(SUPPORTED_PHOTOS_MESSAGE)
  }

  val storedBitmap = scaleBitmapIfNeeded(decodedUpload.bitmap, MAX_STORED_LONG_EDGE)
  if (storedBitmap !== decodedUpload.bitmap) {
    decodedUpload.bitmap.recycle()
  }
  val now = System.currentTimeMillis()
  val id = UUID.randomUUID().toString()
  val storedFileName = "$now-${id.take(8)}.jpg"
  val outputFile = File(uploadedPhotosDirectory(context), storedFileName)

  val wroteFile = writeBitmapAsJpeg(storedBitmap, outputFile)
  storedBitmap.recycle()

  if (!wroteFile) {
    outputFile.delete()
    return PhotoSaveResult.Failure("Could not save that photo.")
  }

  val photo =
      PhotoItem.Uploaded(
          id = id,
          displayName = sanitizeDisplayName(originalFileName),
          fileName = storedFileName,
          createdAtMs = now,
          width = decodedUpload.width,
          height = decodedUpload.height,
      )
  val updatedPhotos = loadUploadedPhotosBlocking(context) + photo
  writeUploadedPhotosBlocking(context, updatedPhotos)

  return PhotoSaveResult.Success(photo)
}

private fun loadBundledPhotoNames(context: Context): List<String> =
    context.assets
        .list(PHOTO_ASSET_DIR)
        .orEmpty()
        .filter(::isSupportedPhoto)
        .sortedWith(String.CASE_INSENSITIVE_ORDER)

private fun loadUploadedPhotos(context: Context): List<PhotoItem.Uploaded> =
    synchronized(photoStoreLock) { loadUploadedPhotosBlocking(context) }

private fun loadUploadedPhotosBlocking(context: Context): List<PhotoItem.Uploaded> {
  val metadataFile = uploadedPhotosMetadataFile(context)
  if (!metadataFile.exists()) {
    return emptyList()
  }

  return runCatching {
        val jsonArray = JSONArray(metadataFile.readText())
        buildList {
          for (index in 0 until jsonArray.length()) {
            val item = jsonArray.getJSONObject(index)
            val photo =
                PhotoItem.Uploaded(
                    id = item.getString("id"),
                    displayName = item.optString("displayName", item.getString("fileName")),
                    fileName = item.getString("fileName"),
                    createdAtMs = item.optLong("createdAtMs", 0L),
                    width = item.optInt("width", 0),
                    height = item.optInt("height", 0),
                )
            if (File(uploadedPhotosDirectory(context), photo.fileName).exists()) {
              add(photo)
            }
          }
        }
      }
      .getOrDefault(emptyList())
      .sortedBy { it.createdAtMs }
}

private fun writeUploadedPhotosBlocking(context: Context, photos: List<PhotoItem.Uploaded>) {
  val jsonArray = JSONArray()
  photos.forEach { photo ->
    jsonArray.put(
        JSONObject()
            .put("id", photo.id)
            .put("displayName", photo.displayName)
            .put("fileName", photo.fileName)
            .put("createdAtMs", photo.createdAtMs)
            .put("width", photo.width)
            .put("height", photo.height)
    )
  }
  uploadedPhotosMetadataFile(context).writeText(jsonArray.toString())
}

private fun uploadedPhotosDirectory(context: Context): File =
    File(context.filesDir, UPLOADED_PHOTOS_DIR).also { it.mkdirs() }

private fun uploadedPhotosMetadataFile(context: Context): File =
    File(uploadedPhotosDirectory(context), UPLOADED_PHOTOS_METADATA)

fun iCloudPhotosDirectory(context: Context): File =
    File(context.filesDir, ICLOUD_PHOTOS_DIR).also { it.mkdirs() }

fun writeValidatedPhotoJpeg(bytes: ByteArray, outputFile: File): StoredPhotoFile? {
  val decodedUpload = decodeUploadedPhoto(bytes) ?: return null
  if (!isSupportedMimeType(decodedUpload.mimeType)) {
    decodedUpload.bitmap.recycle()
    return null
  }

  val storedBitmap = scaleBitmapIfNeeded(decodedUpload.bitmap, MAX_STORED_LONG_EDGE)
  if (storedBitmap !== decodedUpload.bitmap) {
    decodedUpload.bitmap.recycle()
  }

  val wroteFile = writeBitmapAsJpeg(storedBitmap, outputFile)
  storedBitmap.recycle()
  return if (wroteFile) {
    StoredPhotoFile(width = decodedUpload.width, height = decodedUpload.height)
  } else {
    outputFile.delete()
    null
  }
}

private fun writeBitmapAsJpeg(bitmap: Bitmap, outputFile: File): Boolean =
    runCatching {
          outputFile.outputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
          }
        }
        .getOrDefault(false)

private fun scaleBitmapIfNeeded(bitmap: Bitmap, maxLongEdge: Int): Bitmap {
  val longEdge = max(bitmap.width, bitmap.height)
  if (longEdge <= maxLongEdge) {
    return bitmap
  }

  val scale = maxLongEdge.toFloat() / longEdge.toFloat()
  val targetWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
  val targetHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
  return Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
}

private data class DecodedUpload(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
    val mimeType: String?,
)

private fun decodeUploadedPhoto(bytes: ByteArray): DecodedUpload? {
  var width = 0
  var height = 0
  var mimeType: String? = null

  return runCatching {
        val bitmap = decodePhotoBitmap(bytes) { imageWidth, imageHeight, imageMimeType ->
          width = imageWidth
          height = imageHeight
          mimeType = imageMimeType
        }
        DecodedUpload(bitmap = bitmap, width = width, height = height, mimeType = mimeType)
      }
      .getOrNull()
}

private fun decodePhotoBitmap(
    bytes: ByteArray,
    onHeaderDecoded: (width: Int, height: Int, mimeType: String?) -> Unit = { _, _, _ -> },
): Bitmap {
  val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
  return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
    val width = info.size.width
    val height = info.size.height
    onHeaderDecoded(width, height, info.mimeType)

    if (width <= 0 || height <= 0) {
      throw IllegalArgumentException("Invalid image dimensions")
    }
    if (width.toLong() * height.toLong() > MAX_UPLOAD_PIXELS) {
      throw IllegalArgumentException("Image dimensions are too large")
    }

    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE)
    decoder.setTargetSampleSize(calculateSampleSize(width, height, MAX_STORED_LONG_EDGE))
  }
}

private fun calculateSampleSize(width: Int, height: Int, maxLongEdge: Int): Int {
  var sampleSize = 1
  var longEdge = max(width, height)
  while (longEdge / 2 >= maxLongEdge) {
    sampleSize *= 2
    longEdge /= 2
  }
  return sampleSize
}

private fun isSupportedPhoto(fileName: String): Boolean {
  val extension = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.US)
  return extension in SUPPORTED_PHOTO_EXTENSIONS
}

private fun isSupportedMimeType(mimeType: String?): Boolean =
    mimeType in setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif")

private fun sanitizeDisplayName(fileName: String): String {
  val sanitized =
      fileName
          .substringAfterLast('/')
          .substringAfterLast('\\')
          .replace(Regex("[^A-Za-z0-9._ -]"), "_")
          .take(80)
          .ifBlank { "Uploaded photo" }
  return sanitized
}

private const val PHOTO_ASSET_DIR = "photos"
private const val UPLOADED_PHOTOS_DIR = "photos"
private const val UPLOADED_PHOTOS_METADATA = "photos.json"
private const val ICLOUD_PHOTOS_DIR = "icloud_shared_album"
const val MAX_UPLOAD_BYTES = 10 * 1024 * 1024
private const val MAX_UPLOAD_PIXELS = 32_000_000L
private const val MAX_STORED_LONG_EDGE = 4096
private const val JPEG_QUALITY = 90
private const val SUPPORTED_PHOTOS_MESSAGE = "Only JPG, PNG, WebP, HEIC, and HEIF photos are supported."
private val SUPPORTED_PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")
