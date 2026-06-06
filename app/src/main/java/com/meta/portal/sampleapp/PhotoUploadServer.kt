/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Locale
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

data class UploadServerInfo(val url: String, val code: String, val port: Int)

class PhotoUploadServer(
    private val context: Context,
    private val onPhotoUploaded: (String) -> Unit,
    private val onStatusChanged: (String) -> Unit,
) {
  private val mainHandler = Handler(Looper.getMainLooper())
  private val accessCode = generateAccessCode()
  @Volatile private var serverSocket: ServerSocket? = null
  @Volatile private var running = false

  fun start(): UploadServerInfo {
    val socket = ServerSocket(0)
    serverSocket = socket
    running = true

    thread(name = "portal-photo-upload-server") {
      postStatus("Upload server running.")
      while (running) {
        try {
          val client = socket.accept()
          thread(name = "portal-photo-upload-client") { handleClient(client) }
        } catch (_: Exception) {
          if (running) {
            postStatus("Upload server stopped unexpectedly.")
          }
        }
      }
    }

    val port = socket.localPort
    val hostAddress = findLocalIpAddress() ?: "127.0.0.1"
    val url = "http://$hostAddress:$port/upload/$accessCode"
    return UploadServerInfo(url = url, code = accessCode, port = port)
  }

  fun stop() {
    running = false
    runCatching { serverSocket?.close() }
    serverSocket = null
    postStatus("Upload server stopped.")
  }

  private fun handleClient(socket: Socket) {
    socket.use { client ->
      val input = client.getInputStream()
      val output = client.getOutputStream()

      if (!client.inetAddress.isLoopbackAddress &&
          !client.inetAddress.isLinkLocalAddress &&
          !client.inetAddress.isSiteLocalAddress) {
        output.writeTextResponse(403, "Local network only")
        return
      }

      val requestLine = input.readAsciiLine() ?: return
      val requestParts = requestLine.split(" ")
      if (requestParts.size < 2) {
        output.writeTextResponse(400, "Bad request")
        return
      }

      val method = requestParts[0].uppercase(Locale.US)
      val requestTarget = requestParts[1]
      val path = requestTarget.substringBefore('?')
      val query = requestTarget.substringAfter('?', missingDelimiterValue = "")
      val headers = readHeaders(input)
      val expectedPath = "/upload/$accessCode"

      if (path != expectedPath) {
        output.writeTextResponse(403, "Invalid upload code")
        return
      }

      when (method) {
        "GET" -> output.writeHtmlResponse(uploadPageHtml(expectedPath, queryMessage(query)))
        "POST" -> handleUpload(input, output, headers)
        else -> output.writeTextResponse(405, "Method not allowed")
      }
    }
  }

  private fun handleUpload(
      input: InputStream,
      output: OutputStream,
      headers: Map<String, String>,
  ) {
    val contentLength =
        headers["content-length"]?.toIntOrNull()
            ?: run {
              output.writeTextResponse(411, "Missing content length")
              return
            }
    if (contentLength > MAX_UPLOAD_BYTES + MULTIPART_OVERHEAD_BYTES) {
      output.writeRedirect(uploadResultLocation("Photo is larger than 10 MB."))
      postStatus("Rejected upload larger than 10 MB.")
      return
    }

    val contentType = headers["content-type"].orEmpty()
    val boundary = contentType.substringAfter("boundary=", missingDelimiterValue = "")
    if (!contentType.startsWith("multipart/form-data") || boundary.isBlank()) {
      output.writeRedirect(uploadResultLocation("Expected a photo upload form."))
      return
    }

    val body = input.readExactBytes(contentLength)
    val uploadedFiles = extractMultipartFiles(body, boundary)
    if (uploadedFiles.isEmpty()) {
      output.writeRedirect(uploadResultLocation("Choose a photo before uploading."))
      return
    }

    var successCount = 0
    var lastMessage = ""
    uploadedFiles.forEach { file ->
      when (val result = runBlocking { saveUploadedPhoto(context, file.fileName, file.bytes) }) {
        is PhotoSaveResult.Success -> {
          successCount += 1
          lastMessage = "Uploaded ${result.photo.displayName}."
          mainHandler.post { onPhotoUploaded(result.photo.displayName) }
        }
        is PhotoSaveResult.Failure -> lastMessage = result.reason
      }
    }

    val message =
        if (successCount > 0) {
          "Uploaded $successCount photo${if (successCount == 1) "" else "s"}."
        } else {
          lastMessage.ifBlank { "Upload failed." }
        }
    postStatus(message)
    output.writeRedirect(uploadResultLocation(message))
  }

  private fun postStatus(message: String) {
    mainHandler.post { onStatusChanged(message) }
  }

  private fun uploadResultLocation(message: String): String =
      "/upload/$accessCode?message=${URLEncoder.encode(message, "UTF-8")}"
}

private data class MultipartFile(val fileName: String, val bytes: ByteArray)

private fun extractMultipartFiles(body: ByteArray, boundary: String): List<MultipartFile> {
  val rawBody = body.toString(Charsets.ISO_8859_1)
  val marker = "--$boundary"
  return rawBody
      .split(marker)
      .mapNotNull { part ->
        val headerEnd = part.indexOf("\r\n\r\n")
        if (headerEnd == -1) {
          return@mapNotNull null
        }
        val headers = part.substring(0, headerEnd)
        if (!headers.contains("Content-Disposition", ignoreCase = true)) {
          return@mapNotNull null
        }
        val fileName = Regex("filename=\"([^\"]*)\"").find(headers)?.groupValues?.get(1).orEmpty()
        if (fileName.isBlank()) {
          return@mapNotNull null
        }
        val contentStart = headerEnd + 4
        var content = part.substring(contentStart)
        if (content.endsWith("\r\n")) {
          content = content.dropLast(2)
        }
        MultipartFile(fileName = fileName, bytes = content.toByteArray(Charsets.ISO_8859_1))
      }
}

private fun readHeaders(input: InputStream): Map<String, String> {
  val headers = mutableMapOf<String, String>()
  while (true) {
    val line = input.readAsciiLine() ?: break
    if (line.isBlank()) {
      break
    }
    val separator = line.indexOf(':')
    if (separator > 0) {
      headers[line.substring(0, separator).lowercase(Locale.US)] = line.substring(separator + 1).trim()
    }
  }
  return headers
}

private fun InputStream.readAsciiLine(): String? {
  val buffer = ByteArrayOutputStream()
  while (true) {
    val value = read()
    if (value == -1) {
      return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
    }
    if (value == '\n'.code) {
      break
    }
    if (value != '\r'.code) {
      buffer.write(value)
    }
  }
  return buffer.toString("ISO-8859-1")
}

private fun InputStream.readExactBytes(length: Int): ByteArray {
  val result = ByteArray(length)
  var offset = 0
  while (offset < length) {
    val read = read(result, offset, length - offset)
    if (read == -1) {
      break
    }
    offset += read
  }
  return if (offset == length) result else result.copyOf(offset)
}

private fun OutputStream.writeHtmlResponse(html: String) {
  writeResponse(200, "text/html; charset=utf-8", html)
}

private fun OutputStream.writeTextResponse(status: Int, body: String) {
  writeResponse(status, "text/plain; charset=utf-8", body)
}

private fun OutputStream.writeRedirect(location: String) {
  val body = "See: $location"
  val bodyBytes = body.toByteArray(Charsets.UTF_8)
  val headers =
      "HTTP/1.1 303 See Other\r\n" +
          "Location: $location\r\n" +
          "Content-Type: text/plain; charset=utf-8\r\n" +
          "Content-Length: ${bodyBytes.size}\r\n" +
          "Connection: close\r\n" +
          "\r\n"
  write(headers.toByteArray(Charsets.UTF_8))
  write(bodyBytes)
  flush()
}

private fun OutputStream.writeResponse(status: Int, contentType: String, body: String) {
  val bodyBytes = body.toByteArray(Charsets.UTF_8)
  val statusText =
      when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        403 -> "Forbidden"
        405 -> "Method Not Allowed"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        else -> "Error"
      }
  val headers =
      "HTTP/1.1 $status $statusText\r\n" +
          "Content-Type: $contentType\r\n" +
          "Content-Length: ${bodyBytes.size}\r\n" +
          "Connection: close\r\n" +
          "\r\n"
  write(headers.toByteArray(Charsets.UTF_8))
  write(bodyBytes)
  flush()
}

private fun uploadPageHtml(path: String, message: String?): String {
  val statusHtml =
      message
          ?.takeIf { it.isNotBlank() }
          ?.let { """<p class="status">${escapeHtml(it)}</p>""" }
          .orEmpty()

  return """
    <!doctype html>
    <html>
    <head>
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <title>Portal Photo Upload</title>
      <style>
        body { background:#1A1A1A; color:#F0F0F0; font-family:sans-serif; margin:32px; }
        main { max-width:560px; margin:auto; }
        input, button { box-sizing:border-box; font-size:18px; width:100%; margin-top:16px; padding:14px; }
        button { background:#0866FF; border:0; color:#F0F0F0; border-radius:999px; }
        p { color:#DADADA; line-height:1.4; }
        .notice { background:#2B2B2B; border-left:4px solid #0866FF; padding:12px; }
        .status { color:#F0F0F0; font-weight:bold; }
      </style>
    </head>
    <body>
      <main>
        <h1>Portal Photo Upload</h1>
        $statusHtml
        <p>Choose one JPG, PNG, WebP, HEIC, or HEIF photo under 10 MB. Keep this page on your trusted home Wi-Fi.</p>
        <p class="notice">Your browser may warn that this form is not secure because this temporary local page uses HTTP instead of HTTPS. Use it only on a trusted private Wi-Fi network.</p>
        <form action="$path" method="post" enctype="multipart/form-data">
          <input type="file" name="photo" accept="image/jpeg,image/png,image/webp,image/heic,image/heif,.heic,.heif" required>
          <button type="submit">Upload Photo</button>
        </form>
      </main>
    </body>
    </html>
    """
        .trimIndent()
}

private fun queryMessage(query: String): String? =
    query
        .split('&')
        .firstOrNull { it.startsWith("message=") }
        ?.substringAfter('=')
        ?.let { URLDecoder.decode(it, "UTF-8") }

private fun escapeHtml(value: String): String =
    value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

private fun findLocalIpAddress(): String? {
  return NetworkInterface.getNetworkInterfaces().asSequence().flatMap { networkInterface ->
    networkInterface.inetAddresses.asSequence()
  }
      .filterIsInstance<Inet4Address>()
      .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
      ?.hostAddress
}

private fun generateAccessCode(): String {
  val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
  val random = SecureRandom()
  return buildString {
    repeat(6) { append(alphabet[random.nextInt(alphabet.length)]) }
  }
}

private const val MULTIPART_OVERHEAD_BYTES = 512 * 1024
