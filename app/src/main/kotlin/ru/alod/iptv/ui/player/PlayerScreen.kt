package ru.alod.iptv.ui.player

import android.graphics.Color as AndroidColor
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.videolan.libvlc.util.VLCVideoLayout
import ru.alod.iptv.IptvApplication
import ru.alod.iptv.R

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
  channelId: Long,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
  viewModel: PlayerViewModel = run {
    val application = LocalContext.current.applicationContext as IptvApplication
    viewModel {
      PlayerViewModel(
        application,
        application.container.repository,
        channelId,
        application.container.mediaItemFactory,
        application.container.mediaSourceFactory,
        libVlcPlayerFactory = application.container.libVlcPlayerFactory,
      )
    }
  },
) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  BackHandler {
    viewModel.pause()
    onBack()
  }
  val lifecycleOwner = LocalLifecycleOwner.current
  val activity = LocalActivity.current as? ComponentActivity
  var areControlsVisible by remember { mutableStateOf(false) }
  var showAudioTracks by remember { mutableStateOf(false) }
  var resizeMode by rememberSaveable { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }

  DisposableEffect(lifecycleOwner, viewModel) {
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_START -> viewModel.resume()
        Lifecycle.Event.ON_STOP -> viewModel.pause()
        else -> Unit
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      lifecycleOwner.lifecycle.removeObserver(observer)
      viewModel.pause()
    }
  }

  DisposableEffect(activity) {
    activity?.enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
    )
    val window = activity?.window
    val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
    controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    onDispose {
      controller?.show(WindowInsetsCompat.Type.systemBars())
      activity?.enableEdgeToEdge()
    }
  }

  LaunchedEffect(activity, areControlsVisible) {
    val window = activity?.window
    val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
    if (areControlsVisible) {
      controller?.show(WindowInsetsCompat.Type.systemBars())
    } else {
      controller?.hide(WindowInsetsCompat.Type.systemBars())
    }
  }

  Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
    AndroidView(
      modifier = Modifier.fillMaxSize(),
      factory = { context ->
        PlayerView(context).apply {
          keepScreenOn = false
          useController = true
          controllerAutoShow = false
          setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
          setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
              areControlsVisible = visibility == View.VISIBLE
            },
          )
          ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)
              ?.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = systemBars.left
                rightMargin = systemBars.right
                bottomMargin = systemBars.bottom
              }
            insets
          }
        }
      },
      update = { view ->
        view.bindPlayer(state.player, resizeMode)
        view.resizeMode = resizeMode
        view.keepScreenOn = state.isPlaybackRequested && state.error == null
      },
      onRelease = { view -> view.bindPlayer(null, resizeMode) },
    )
    if (areControlsVisible) {
      CenterAlignedTopAppBar(
        modifier = Modifier.align(Alignment.TopCenter),
        title = { Text(state.channel?.name ?: stringResource(R.string.app_name)) },
        navigationIcon = {
          IconButton(onClick = {
            viewModel.pause()
            onBack()
          }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
          }
        },
        actions = {
          if (state.audioTracks.size > 1) {
            IconButton(onClick = { showAudioTracks = true }) {
              Icon(Icons.Default.Audiotrack, contentDescription = stringResource(R.string.audio_tracks))
            }
          }
          IconButton(onClick = {
            resizeMode = when (resizeMode) {
              AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_FILL
              AspectRatioFrameLayout.RESIZE_MODE_FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
              else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
          }) {
            Icon(Icons.Default.AspectRatio, contentDescription = stringResource(R.string.aspect_ratio))
          }
        },
        colors = TopAppBarDefaults.topAppBarColors(
          containerColor = Color.Black.copy(alpha = 0.65f),
          titleContentColor = Color.White,
          navigationIconContentColor = Color.White,
          actionIconContentColor = Color.White,
        ),
      )
    }
    if (showAudioTracks) {
      AlertDialog(
        onDismissRequest = { showAudioTracks = false },
        title = { Text(stringResource(R.string.audio_tracks)) },
        text = {
          Column(Modifier.verticalScroll(rememberScrollState())) {
            state.audioTracks.forEach { track ->
              Row(
                modifier = Modifier
                  .fillMaxWidth()
                  .selectable(
                    selected = track.isSelected,
                    onClick = {
                      viewModel.selectAudioTrack(track)
                      showAudioTracks = false
                    },
                    role = Role.RadioButton,
                  )
                  .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                RadioButton(selected = track.isSelected, onClick = null)
                Text(track.label ?: stringResource(R.string.audio_track_number, track.number))
              }
            }
          }
        },
        confirmButton = {
          TextButton(onClick = { showAudioTracks = false }) {
            Text(stringResource(R.string.close))
          }
        },
      )
    }
    if ((state.isLoading || state.isBuffering) && state.error == null) {
      CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
    }
    state.error?.let { error ->
      Column(
        modifier = Modifier.align(Alignment.Center).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(playerErrorText(error), color = Color.White, modifier = Modifier.padding(bottom = 16.dp))
        if (error != PlayerError.NOT_FOUND) {
          Button(onClick = viewModel::retry) { Text(stringResource(R.string.retry)) }
        }
        TextButton(onClick = {
          viewModel.pause()
          onBack()
        }) { Text(stringResource(R.string.back)) }
      }
    }
  }
}

private const val LIBVLC_LAYOUT_TAG = "libvlc_video_layout"

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
private fun PlayerView.bindPlayer(player: Player?, resizeMode: Int) {
  val contentFrame = findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
  val previousLayout = contentFrame?.findViewWithTag<VLCVideoLayout>(LIBVLC_LAYOUT_TAG)
  if (this.player !== player && previousLayout != null) {
    (this.player as? LibVlcPlayer)?.detachVideoLayout(previousLayout)
  }
  this.player = player
  if (player is LibVlcPlayer && contentFrame != null) {
    val layout = previousLayout ?: VLCVideoLayout(context).apply {
      tag = LIBVLC_LAYOUT_TAG
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
      )
      setOnClickListener { this@bindPlayer.performClick() }
      contentFrame.addView(this)
    }
    player.attachVideoLayout(layout)
    player.setResizeMode(resizeMode)
  } else if (previousLayout != null) {
    contentFrame.removeView(previousLayout)
  }
}

@Composable
private fun playerErrorText(error: PlayerError): String = stringResource(
  when (error) {
    PlayerError.NETWORK -> R.string.player_error_network
    PlayerError.TIMEOUT -> R.string.player_error_timeout
    PlayerError.UNSUPPORTED -> R.string.player_error_unsupported
    PlayerError.NOT_FOUND -> R.string.player_channel_not_found
    PlayerError.GENERIC -> R.string.player_error_generic
  },
)
