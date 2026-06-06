/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.content.Context
import android.graphics.BitmapFactory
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.meta.portal.sampleapp.ui.theme.SampleAppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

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
  val photoNames by produceState<List<String>?>(initialValue = null, context) {
    value = loadBundledPhotoNames(context)
  }

  when {
    photoNames == null -> LoadingScreen(modifier = modifier)
    photoNames.isNullOrEmpty() -> EmptyPhotoScreen(modifier = modifier)
    else -> SlideshowScreen(photoNames = photoNames.orEmpty(), modifier = modifier)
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
private fun SlideshowScreen(photoNames: List<String>, modifier: Modifier = Modifier) {
  var currentIndex by rememberSaveable(photoNames.size) { mutableIntStateOf(0) }
  var isPaused by rememberSaveable { mutableStateOf(false) }
  var controlsVisible by rememberSaveable { mutableStateOf(false) }
  var controlsInteractionCount by rememberSaveable { mutableIntStateOf(0) }
  val safeIndex = currentIndex.coerceIn(photoNames.indices)
  val currentPhotoName = photoNames[safeIndex]
  val context = LocalContext.current
  val photoBitmap by produceState<ImageBitmap?>(initialValue = null, context, currentPhotoName) {
    value = loadBundledPhoto(context, currentPhotoName)
  }
  val revealControls = {
    controlsVisible = true
    controlsInteractionCount += 1
  }
  SetSystemBarsVisible(controlsVisible)

  LaunchedEffect(photoNames.size, isPaused) {
    while (!isPaused && photoNames.size > 1) {
      delay(SLIDE_INTERVAL_MS)
      currentIndex = (currentIndex + 1) % photoNames.size
    }
  }

  LaunchedEffect(controlsVisible, controlsInteractionCount) {
    if (controlsVisible) {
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
    when (val bitmap = photoBitmap) {
      null -> LoadingScreen(modifier = modifier)
      else ->
          Image(
              bitmap = bitmap,
              contentDescription = currentPhotoName,
              contentScale = ContentScale.Fit,
              modifier = Modifier.fillMaxSize(),
          )
    }
    if (controlsVisible) {
      PortalSystemOverlayScrim(modifier = Modifier.align(Alignment.TopCenter))
    }
    if (controlsVisible) {
      SlideshowControls(
          currentIndex = safeIndex,
          totalPhotos = photoNames.size,
          fileName = currentPhotoName,
          isPaused = isPaused,
          onPrevious = {
            revealControls()
            currentIndex = if (currentIndex == 0) photoNames.lastIndex else currentIndex - 1
          },
          onNext = {
            revealControls()
            currentIndex = (currentIndex + 1) % photoNames.size
          },
          onTogglePaused = {
            revealControls()
            isPaused = !isPaused
          },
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
      Button(onClick = onPrevious, modifier = Modifier.heightIn(min = 52.dp)) {
        Text(stringResource(R.string.btn_previous))
      }
      Spacer(modifier = Modifier.width(16.dp))
      Button(onClick = onTogglePaused, modifier = Modifier.heightIn(min = 52.dp)) {
        Text(stringResource(if (isPaused) R.string.btn_resume else R.string.btn_pause))
      }
      Spacer(modifier = Modifier.width(16.dp))
      Button(onClick = onNext, modifier = Modifier.heightIn(min = 52.dp)) {
        Text(stringResource(R.string.btn_next))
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

private suspend fun loadBundledPhotoNames(context: Context): List<String> =
    withContext(Dispatchers.IO) {
      context.assets
          .list(PHOTO_ASSET_DIR)
          .orEmpty()
          .filter(::isSupportedPhoto)
          .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

private suspend fun loadBundledPhoto(context: Context, fileName: String): ImageBitmap? =
    withContext(Dispatchers.IO) {
      runCatching {
            context.assets.open("$PHOTO_ASSET_DIR/$fileName").use { input ->
              BitmapFactory.decodeStream(input)?.asImageBitmap()
            }
          }
          .getOrNull()
    }

private fun isSupportedPhoto(fileName: String): Boolean {
  val extension = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
  return extension in SUPPORTED_PHOTO_EXTENSIONS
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

private const val PHOTO_ASSET_DIR = "photos"
private const val SLIDE_INTERVAL_MS = 10_000L
private const val CONTROLS_AUTO_HIDE_MS = 4_000L
private val PORTAL_SYSTEM_OVERLAY_HEIGHT = 64.dp
private val SUPPORTED_PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
