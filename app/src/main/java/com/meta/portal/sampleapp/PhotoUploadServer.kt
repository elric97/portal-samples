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
import org.json.JSONObject

data class UploadServerInfo(val url: String, val code: String, val port: Int)

class PhotoUploadServer(
    private val context: Context,
    private val onPhotoUploaded: (String) -> Unit,
    private val onPhotoLibraryChanged: () -> Unit,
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

    thread(isDaemon = true, name = "portal-photo-upload-server") {
      postStatus("Upload server running.")
      while (running) {
        try {
          val client = socket.accept()
          thread(isDaemon = true, name = "portal-photo-upload-client") {
            runCatching { handleClient(client) }
          }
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
      client.soTimeout = CLIENT_SOCKET_TIMEOUT_MS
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
      val expectedUploadPath = "/upload/$accessCode"
      val expectedICloudPath = "/icloud/$accessCode"

      if (path != expectedUploadPath && path != expectedICloudPath) {
        output.writeTextResponse(403, "Invalid upload code")
        return
      }

      when (method) {
        "GET" -> output.writeHtmlResponse(uploadPageHtml(expectedUploadPath, expectedICloudPath, queryMessage(query)))
        "POST" -> {
          if (path == expectedUploadPath) {
            handleUpload(input, output, headers)
          } else {
            handleICloudAlbum(input, output, headers)
          }
        }
        else -> output.writeTextResponse(405, "Method not allowed")
      }
    }
  }

  private fun handleUpload(
      input: InputStream,
      output: OutputStream,
      headers: Map<String, String>,
  ) {
    val wantsJson = headers["x-portal-upload-fetch"] == "1"
    val contentLength =
        headers["content-length"]?.toIntOrNull()
            ?: run {
              output.writeUploadResult(411, "Missing content length", 0, wantsJson)
              return
            }
    if (contentLength > MAX_UPLOAD_BATCH_BYTES + MULTIPART_OVERHEAD_BYTES) {
      output.writeUploadResult(413, UPLOAD_BATCH_LIMIT_MESSAGE, 0, wantsJson)
      postStatus("Rejected upload batch larger than the configured limit.")
      return
    }

    val contentType = headers["content-type"].orEmpty()
    val boundary = contentType.substringAfter("boundary=", missingDelimiterValue = "")
    if (!contentType.startsWith("multipart/form-data") || boundary.isBlank()) {
      output.writeUploadResult(400, "Expected a photo upload form.", 0, wantsJson)
      return
    }

    val body = input.readExactBytes(contentLength)
    val uploadedFiles = extractMultipartFiles(body, boundary)
    if (uploadedFiles.isEmpty()) {
      output.writeUploadResult(400, "Choose a photo before uploading.", 0, wantsJson)
      return
    }
    if (uploadedFiles.size > MAX_UPLOAD_FILES_PER_BATCH) {
      output.writeUploadResult(413, UPLOAD_BATCH_LIMIT_MESSAGE, 0, wantsJson)
      postStatus("Rejected upload batch with too many photos.")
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
    val status = if (successCount > 0) 200 else 400
    output.writeUploadResult(status, message, successCount, wantsJson)
  }

  private fun handleICloudAlbum(
      input: InputStream,
      output: OutputStream,
      headers: Map<String, String>,
  ) {
    val wantsJson = headers["x-portal-icloud-fetch"] == "1"
    val contentLength =
        headers["content-length"]?.toIntOrNull()
            ?: run {
              output.writeICloudResult(411, "Missing content length", wantsJson)
              return
            }
    if (contentLength > MAX_ICLOUD_FORM_BYTES) {
      output.writeICloudResult(413, "Shared album URL is too long.", wantsJson)
      return
    }

    val contentType = headers["content-type"].orEmpty()
    if (!contentType.startsWith("application/x-www-form-urlencoded")) {
      output.writeICloudResult(400, "Expected an iCloud Shared Album URL form.", wantsJson)
      return
    }

    val body = input.readExactBytes(contentLength).toString(Charsets.UTF_8)
    val albumUrl = parseFormEncoded(body)["url"].orEmpty()
    if (albumUrl.isBlank()) {
      output.writeICloudResult(400, "Paste a public iCloud Shared Album URL.", wantsJson)
      return
    }

    val message =
        when (val result = runBlocking { configureICloudSharedAlbum(context, albumUrl) }) {
          is ICloudAlbumSyncResult.Success -> {
            mainHandler.post { onPhotoLibraryChanged() }
            "Cached ${result.photoCount} iCloud photo${if (result.photoCount == 1) "" else "s"}."
          }
          is ICloudAlbumSyncResult.Failure -> result.reason
        }
    postStatus(message)
    output.writeICloudResult(if (message.startsWith("Cached")) 200 else 400, message, wantsJson)
  }

  private fun postStatus(message: String) {
    mainHandler.post { onStatusChanged(message) }
  }

  private fun uploadResultLocation(message: String): String =
      "/upload/$accessCode?message=${URLEncoder.encode(message, "UTF-8")}"

  private fun iCloudResultLocation(message: String): String =
      "/upload/$accessCode?message=${URLEncoder.encode(message, "UTF-8")}"

  private fun OutputStream.writeUploadResult(
      status: Int,
      message: String,
      uploaded: Int,
      wantsJson: Boolean,
  ) {
    if (wantsJson) {
      writeJsonResponse(
          status,
          JSONObject()
              .put("ok", status in 200..299)
              .put("message", message)
              .put("uploaded", uploaded)
              .toString(),
      )
    } else {
      writeRedirect(uploadResultLocation(message))
    }
  }

  private fun OutputStream.writeICloudResult(status: Int, message: String, wantsJson: Boolean) {
    if (wantsJson) {
      writeJsonResponse(
          status,
          JSONObject().put("ok", status in 200..299).put("message", message).toString(),
      )
    } else {
      writeRedirect(iCloudResultLocation(message))
    }
  }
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

private fun parseFormEncoded(body: String): Map<String, String> =
    body
        .split('&')
        .mapNotNull { part ->
          val separator = part.indexOf('=')
          if (separator < 0) {
            null
          } else {
            val key = URLDecoder.decode(part.substring(0, separator), "UTF-8")
            val value = URLDecoder.decode(part.substring(separator + 1), "UTF-8")
            key to value
          }
        }
        .toMap()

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

private fun OutputStream.writeJsonResponse(status: Int, body: String) {
  writeResponse(status, "application/json; charset=utf-8", body)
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

private fun uploadPageHtml(path: String, iCloudPath: String, message: String?): String {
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
        body { background:#1A1A1A; color:#F0F0F0; font-family:sans-serif; margin:24px; }
        main { max-width:560px; margin:auto; }
        input, button { box-sizing:border-box; font-size:18px; width:100%; margin-top:14px; padding:14px; }
        button { background:#0866FF; border:0; color:#F0F0F0; border-radius:999px; }
        button:disabled { background:#555; color:#AAA; }
        input { background:#F0F0F0; border:0; border-radius:8px; color:#1A1A1A; }
        h2 { font-size:22px; margin:28px 0 0; }
        p { color:#DADADA; line-height:1.4; }
        ul { list-style:none; margin:16px 0 0; padding:0; }
        li { align-items:center; background:#2B2B2B; border-radius:8px; display:flex; gap:12px; justify-content:space-between; margin-top:10px; padding:12px; }
        li span { min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
        li button { flex:0 0 auto; font-size:14px; margin:0; padding:8px 12px; width:auto; }
        .notice { background:#2B2B2B; border-left:4px solid #0866FF; padding:12px; }
        .status { color:#F0F0F0; font-weight:bold; }
        .secondary { background:#3A3A3A; }
        .empty { color:#AFAFAF; margin-top:16px; }
      </style>
    </head>
    <body>
      <main>
        <h1>Portal Photo Upload</h1>
        $statusHtml
        <p>Add up to $MAX_UPLOAD_QUEUE_FILES photos to the queue, review them, then upload all. Each JPG, PNG, WebP, HEIC, or HEIF photo must be under 10 MB.</p>
        <p class="notice">Your browser may warn that this form is not secure because this temporary local page uses HTTP instead of HTTPS. Use it only on a trusted private Wi-Fi network.</p>
        <input id="photo-picker" type="file" accept="image/*,.heic,.heif" multiple hidden>
        <button id="add-photos" type="button">Add Photos</button>
        <ul id="photo-list" aria-live="polite"></ul>
        <p id="empty-queue" class="empty">No photos selected yet.</p>
        <button id="upload-all" type="button" disabled>Upload All</button>
        <p id="upload-status" class="status" aria-live="polite"></p>

        <h2>iCloud Shared Album</h2>
        <p>Paste a public iCloud Shared Album link to cache its photos on this Portal. No Apple ID or password is used.</p>
        <input id="icloud-url" type="url" inputmode="url" placeholder="https://www.icloud.com/sharedalbum/#..." autocomplete="off">
        <button id="cache-icloud" type="button" class="secondary">Cache Album</button>
        <p id="icloud-status" class="status" aria-live="polite"></p>

        <noscript>
          <form action="$path" method="post" enctype="multipart/form-data">
            <input type="file" name="photos" accept="image/*,.heic,.heif" multiple required>
            <button type="submit">Upload Photos</button>
          </form>
          <form action="$iCloudPath" method="post">
            <input type="url" name="url" placeholder="https://www.icloud.com/sharedalbum/#..." required>
            <button type="submit">Cache iCloud Album</button>
          </form>
        </noscript>
      </main>
      <script>
        (function () {
          var uploadPath = "$path";
          var iCloudPath = "$iCloudPath";
          var maxQueueFiles = $MAX_UPLOAD_QUEUE_FILES;
          var maxBytes = $MAX_UPLOAD_BYTES;
          var queuedFiles = [];
          var picker = document.getElementById("photo-picker");
          var addButton = document.getElementById("add-photos");
          var uploadButton = document.getElementById("upload-all");
          var list = document.getElementById("photo-list");
          var emptyQueue = document.getElementById("empty-queue");
          var status = document.getElementById("upload-status");
          var iCloudUrl = document.getElementById("icloud-url");
          var iCloudButton = document.getElementById("cache-icloud");
          var iCloudStatus = document.getElementById("icloud-status");

          function setStatus(message) {
            status.textContent = message;
          }

          function setICloudStatus(message) {
            iCloudStatus.textContent = message;
          }

          function formatBytes(bytes) {
            if (bytes >= 1024 * 1024) {
              return (bytes / 1024 / 1024).toFixed(1) + " MB";
            }
            return Math.max(1, Math.round(bytes / 1024)) + " KB";
          }

          function renderQueue() {
            list.innerHTML = "";
            queuedFiles.forEach(function (file, index) {
              var item = document.createElement("li");
              var label = document.createElement("span");
              var remove = document.createElement("button");
              label.textContent = file.name + " (" + formatBytes(file.size) + ")";
              remove.type = "button";
              remove.className = "secondary";
              remove.textContent = "Remove";
              remove.addEventListener("click", function () {
                queuedFiles.splice(index, 1);
                renderQueue();
              });
              item.appendChild(label);
              item.appendChild(remove);
              list.appendChild(item);
            });
            emptyQueue.style.display = queuedFiles.length === 0 ? "block" : "none";
            uploadButton.disabled = queuedFiles.length === 0;
          }

          addButton.addEventListener("click", function () {
            picker.click();
          });

          picker.addEventListener("change", function () {
            var selected = Array.prototype.slice.call(picker.files || []);
            var added = 0;
            selected.forEach(function (file) {
              if (queuedFiles.length >= maxQueueFiles) {
                return;
              }
              if (file.size > maxBytes) {
                setStatus(file.name + " is larger than 10 MB.");
                return;
              }
              queuedFiles.push(file);
              added += 1;
            });
            picker.value = "";
            renderQueue();
            if (queuedFiles.length >= maxQueueFiles) {
              setStatus("Queue limit reached. Upload these photos, then add more.");
            } else if (added > 0) {
              setStatus("Ready to upload " + queuedFiles.length + " photo" + (queuedFiles.length === 1 ? "." : "s."));
            }
          });

          uploadButton.addEventListener("click", function () {
            if (queuedFiles.length === 0) {
              setStatus("Add photos before uploading.");
              return;
            }
            uploadButton.disabled = true;
            addButton.disabled = true;
            uploadQueuedFiles();
          });

          iCloudButton.addEventListener("click", async function () {
            var url = (iCloudUrl.value || "").trim();
            if (!url) {
              setICloudStatus("Paste a public iCloud Shared Album URL.");
              return;
            }

            iCloudButton.disabled = true;
            setICloudStatus("Caching album. This can take a few minutes for large albums.");
            try {
              var response = await fetch(iCloudPath, {
                method: "POST",
                headers: {
                  "Content-Type": "application/x-www-form-urlencoded",
                  "X-Portal-ICloud-Fetch": "1"
                },
                body: "url=" + encodeURIComponent(url)
              });
              var result = await response.json();
              setICloudStatus(result.message || "Album sync finished.");
            } catch (error) {
              setICloudStatus("Could not cache that album. Check the public link and keep the Portal upload panel open.");
            }
            iCloudButton.disabled = false;
          });

          async function uploadQueuedFiles() {
            var filesToUpload = queuedFiles.slice();
            var failedFiles = [];
            var uploaded = 0;

            for (var index = 0; index < filesToUpload.length; index += 1) {
              var file = filesToUpload[index];
              setStatus("Uploading " + (index + 1) + " of " + filesToUpload.length + ": " + file.name);
              var formData = new FormData();
              formData.append("photo", file, file.name);

              try {
                var response = await fetch(uploadPath, {
                  method: "POST",
                  headers: { "X-Portal-Upload-Fetch": "1" },
                  body: formData
                });
                var result = await response.json();
                if (!response.ok || !result.ok) {
                  failedFiles.push(file);
                  setStatus(file.name + ": " + (result.message || "Upload failed."));
                } else {
                  uploaded += result.uploaded || 1;
                }
              } catch (error) {
                failedFiles.push(file);
                setStatus(file.name + ": Upload failed. Check that the Portal upload panel is still open.");
              }
            }

            queuedFiles = failedFiles;
            renderQueue();
            addButton.disabled = false;
            uploadButton.disabled = queuedFiles.length === 0;

            if (failedFiles.length === 0) {
              setStatus("Uploaded " + uploaded + " photo" + (uploaded === 1 ? "." : "s."));
            } else {
              setStatus("Uploaded " + uploaded + ". " + failedFiles.length + " still need attention.");
            }
          }

          renderQueue();
        })();
      </script>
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

private const val MAX_UPLOAD_FILES_PER_BATCH = 3
private const val MAX_UPLOAD_QUEUE_FILES = 20
private const val MAX_UPLOAD_BATCH_BYTES = MAX_UPLOAD_BYTES * MAX_UPLOAD_FILES_PER_BATCH
private const val MULTIPART_OVERHEAD_BYTES = 512 * 1024
private const val CLIENT_SOCKET_TIMEOUT_MS = 30_000
private const val MAX_ICLOUD_FORM_BYTES = 4096
private const val UPLOAD_BATCH_LIMIT_MESSAGE =
    "Choose up to 3 photos at a time. Each photo must be under 10 MB."
