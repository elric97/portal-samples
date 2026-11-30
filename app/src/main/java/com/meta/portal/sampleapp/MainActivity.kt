/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.meta.portal.sampleapp.ui.theme.SampleAppTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    enableEdgeToEdge()
    setContent {
      SampleAppTheme(darkTheme = true, dynamicColor = false) { PhotoFrameScreen() }
    }
  }
}

@Composable
fun PhotoFrameScreen(modifier: Modifier = Modifier) {
  KeepScreenOn()

  val context = LocalContext.current
  var refreshToken by remember { mutableIntStateOf(0) }
  val photos by produceState<List<PhotoItem>?>(initialValue = null, context, refreshToken) {
    value = loadPhotoLibrary(context).shuffled()
  }

  LaunchedEffect(context) {
    suspend fun syncAndRefreshPhotos() {
      when (syncConfiguredICloudSharedAlbum(context.applicationContext)) {
        is ICloudAlbumSyncResult.Success -> refreshToken += 1
        is ICloudAlbumSyncResult.Failure -> Unit
      }
    }

    syncAndRefreshPhotos()
    while (true) {
      delay(ICLOUD_REFRESH_INTERVAL_MS)
      syncAndRefreshPhotos()
    }
  }

  when {
    photos == null -> LoadingScreen(modifier = modifier)
    else ->
        SlideshowScreen(
            photos = photos.orEmpty(),
            onPhotoLibraryChanged = { refreshToken += 1 },
            modifier = modifier,
        )
  }
}

@Composable
private fun KeepScreenOn() {
  val view = LocalView.current
  DisposableEffect(view) {
    view.keepScreenOn = true
    onDispose { view.keepScreenOn = false }
  }
}

@Composable
private fun SetSystemBarsVisible(visible: Boolean) {
  val view = LocalView.current
  SideEffect { view.systemUiVisibility = systemUiFlags(visible) }
  DisposableEffect(view) { onDispose { view.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE } }
}

@Composable
private fun SlideshowScreen(
    photos: List<PhotoItem>,
    onPhotoLibraryChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
  var currentIndex by rememberSaveable(photos.size) { mutableIntStateOf(0) }
  var isPaused by rememberSaveable { mutableStateOf(false) }
  var controlsVisible by rememberSaveable { mutableStateOf(false) }
  var controlsInteractionCount by rememberSaveable { mutableIntStateOf(0) }
  var uploadServer by remember { mutableStateOf<PhotoUploadServer?>(null) }
  var uploadInfo by remember { mutableStateOf<UploadServerInfo?>(null) }
  var uploadStatus by rememberSaveable { mutableStateOf("") }
  var uploadCount by rememberSaveable { mutableIntStateOf(0) }
  var pauseStateBeforeUpload by rememberSaveable { mutableStateOf<Boolean?>(null) }
  val safeIndex = if (photos.isEmpty()) 0 else currentIndex.coerceIn(photos.indices)
  val currentPhoto = photos.getOrNull(safeIndex)
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val photoBitmap by produceState<ImageBitmap?>(initialValue = null, context, currentPhoto) {
    value = currentPhoto?.let { loadPhotoBitmap(context, it) }
  }
  val revealControls = {
    controlsVisible = true
    controlsInteractionCount += 1
  }
  val closeUpload = {
    uploadServer?.stop()
    uploadServer = null
    uploadInfo = null
    uploadStatus = context.getString(R.string.upload_status_stopped)
    pauseStateBeforeUpload?.let { isPaused = it }
    pauseStateBeforeUpload = null
  }
  val startUpload = {
    val wasPaused = pauseStateBeforeUpload ?: isPaused
    uploadServer?.stop()
    uploadCount = 0
    pauseStateBeforeUpload = wasPaused
    uploadStatus = context.getString(R.string.upload_status_starting)
    val server =
        PhotoUploadServer(
            context = context.applicationContext,
            onPhotoUploaded = {
              uploadCount += 1
              onPhotoLibraryChanged()
            },
            onPhotoLibraryChanged = onPhotoLibraryChanged,
            onStatusChanged = { uploadStatus = it },
        )
    runCatching {
          uploadInfo = server.start()
          uploadServer = server
          uploadStatus = context.getString(R.string.upload_status_ready)
          isPaused = true
          revealControls()
        }
        .onFailure {
          uploadServer = null
          uploadInfo = null
          uploadStatus = context.getString(R.string.upload_status_error)
        }
    Unit
  }
  val currentUploadServer by rememberUpdatedState(uploadServer)
  val currentCloseUpload by rememberUpdatedState(closeUpload)
  DisposableEffect(Unit) { onDispose { currentUploadServer?.stop() } }
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_STOP) {
        currentCloseUpload()
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }
  SetSystemBarsVisible(controlsVisible || uploadInfo != null)

  LaunchedEffect(photos.size, isPaused) {
    while (!isPaused && photos.size > 1) {
      delay(SLIDE_INTERVAL_MS)
      currentIndex = (currentIndex + 1) % photos.size
    }
  }

  LaunchedEffect(controlsVisible, controlsInteractionCount, uploadInfo) {
    if (controlsVisible && uploadInfo == null) {
      delay(CONTROLS_AUTO_HIDE_MS)
      controlsVisible = false
    }
  }

  Box(
      modifier =
          modifier
              .fillMaxSize()
              .background(MaterialTheme.colorScheme.background)
              .pointerInput(Unit) { detectTapGestures { revealControls() } }
  ) {
    if (currentPhoto == null) {
      EmptyPhotoScreen(modifier = modifier)
    } else {
      when (val bitmap = photoBitmap) {
        null -> LoadingScreen(modifier = modifier)
        else ->
            Image(
                bitmap = bitmap,
                contentDescription = currentPhoto.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
      }
    }
    if (controlsVisible || uploadInfo != null) {
      PortalSystemOverlayScrim(modifier = Modifier.align(Alignment.TopCenter))
    }
    uploadInfo?.let { info ->
      UploadPanel(
          info = info,
          status = uploadStatus,
          uploadCount = uploadCount,
          onClose = closeUpload,
          modifier = Modifier.align(Alignment.Center),
      )
    }
    if (controlsVisible || uploadInfo != null) {
      SlideshowControls(
          currentIndex = safeIndex,
          totalPhotos = photos.size,
          fileName = currentPhoto?.displayName ?: stringResource(R.string.empty_photos_title),
          isPaused = isPaused,
          onPrevious = {
            revealControls()
            if (photos.isNotEmpty()) {
              currentIndex = if (currentIndex == 0) photos.lastIndex else currentIndex - 1
            }
          },
          onNext = {
            revealControls()
            if (photos.isNotEmpty()) {
              currentIndex = (currentIndex + 1) % photos.size
            }
          },
          onTogglePaused = {
            revealControls()
            isPaused = !isPaused
          },
          onUpload = startUpload,
          modifier = Modifier.align(Alignment.BottomCenter),
      )
    }
  }
}

@Composable
private fun PortalSystemOverlayScrim(modifier: Modifier = Modifier) {
  Box(
      modifier =
          modifier.fillMaxWidth().height(PORTAL_SYSTEM_OVERLAY_HEIGHT).background(Color(0xCC1A1A1A))
  )
}

@Composable
private fun SlideshowControls(
    currentIndex: Int,
    totalPhotos: Int,
    fileName: String,
    isPaused: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onTogglePaused: () -> Unit,
    onUpload: () -> Unit,
    modifier: Modifier = Modifier,
) {
  Surface(
      color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
      contentColor = MaterialTheme.colorScheme.onSurface,
      modifier = modifier.fillMaxWidth(),
  ) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
            text = stringResource(R.string.slideshow_counter, currentIndex + 1, totalPhotos),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = fileName,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
      }
      Spacer(modifier = Modifier.width(16.dp))
      Button(
          onClick = onPrevious,
          enabled = totalPhotos > 0,
          modifier = Modifier.heightIn(min = 52.dp),
      ) {
        Text(stringResource(R.string.btn_previous))
      }
      Spacer(modifier = Modifier.width(16.dp))
      Button(onClick = onTogglePaused, modifier = Modifier.heightIn(min = 52.dp)) {
        Text(stringResource(if (isPaused) R.string.btn_resume else R.string.btn_pause))
      }
      Spacer(modifier = Modifier.width(16.dp))
      Button(
          onClick = onNext,
          enabled = totalPhotos > 0,
          modifier = Modifier.heightIn(min = 52.dp),
      ) {
        Text(stringResource(R.string.btn_next))
      }
      Spacer(modifier = Modifier.width(16.dp))
      Button(onClick = onUpload, modifier = Modifier.heightIn(min = 52.dp)) {
        Text(stringResource(R.string.btn_upload))
      }
    }
  }
}

@Composable
private fun UploadPanel(
    info: UploadServerInfo,
    status: String,
    uploadCount: Int,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
  val qrCode = remember(info.url) { generateQrCode(info.url) }
  Surface(
      color = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f),
      contentColor = MaterialTheme.colorScheme.onSurface,
      modifier = modifier.fillMaxWidth(0.62f),
  ) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(24.dp),
    ) {
      Text(text = stringResource(R.string.upload_title), style = MaterialTheme.typography.headlineSmall)
      Spacer(modifier = Modifier.height(8.dp))
      Text(text = stringResource(R.string.upload_body), style = MaterialTheme.typography.bodyLarge)
      Spacer(modifier = Modifier.height(16.dp))
      Image(
          bitmap = qrCode,
          contentDescription = stringResource(R.string.upload_title),
          modifier = Modifier.size(300.dp),
      )
      Spacer(modifier = Modifier.height(16.dp))
      Text(text = stringResource(R.string.upload_code, info.code), style = MaterialTheme.typography.titleMedium)
      Spacer(modifier = Modifier.height(8.dp))
      Text(text = stringResource(R.string.upload_url_label), style = MaterialTheme.typography.bodyMedium)
      Text(
          text = info.url,
          style = MaterialTheme.typography.bodyMedium,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
      )
      Spacer(modifier = Modifier.height(8.dp))
      Text(text = status, style = MaterialTheme.typography.bodyMedium)
      Text(text = stringResource(R.string.upload_status_count, uploadCount), style = MaterialTheme.typography.bodyMedium)
      Spacer(modifier = Modifier.height(16.dp))
      Button(onClick = onClose, modifier = Modifier.heightIn(min = 52.dp)) {
        Text(stringResource(R.string.btn_close))
      }
    }
  }
}

@Composable
private fun LoadingScreen(modifier: Modifier = Modifier) {
  CenterMessageScreen(
      title = stringResource(R.string.loading_photos),
      body = stringResource(R.string.loading_photos_body),
      modifier = modifier,
  )
}

@Composable
private fun EmptyPhotoScreen(modifier: Modifier = Modifier) {
  CenterMessageScreen(
      title = stringResource(R.string.empty_photos_title),
      body = stringResource(R.string.empty_photos_body),
      modifier = modifier,
  )
}

@Composable
private fun CenterMessageScreen(title: String, body: String, modifier: Modifier = Modifier) {
  Box(
      contentAlignment = Alignment.Center,
      modifier =
          modifier
              .fillMaxSize()
              .background(MaterialTheme.colorScheme.background)
              .padding(top = PORTAL_SYSTEM_OVERLAY_HEIGHT)
              .padding(16.dp),
  ) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      Text(text = title, style = MaterialTheme.typography.headlineSmall)
      Spacer(modifier = Modifier.height(8.dp))
      Text(text = body, style = MaterialTheme.typography.bodyLarge)
    }
  }
}

private fun systemUiFlags(visible: Boolean): Int {
  val stableLayoutFlags =
      View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
          View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
          View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION

  return if (visible) {
    stableLayoutFlags
  } else {
    stableLayoutFlags or
        View.SYSTEM_UI_FLAG_FULLSCREEN or
        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
  }
}

private const val SLIDE_INTERVAL_MS = 10_000L
private const val ICLOUD_REFRESH_INTERVAL_MS = 30L * 60L * 1000L
private const val CONTROLS_AUTO_HIDE_MS = 4_000L
private val PORTAL_SYSTEM_OVERLAY_HEIGHT = 64.dp
