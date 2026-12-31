package com.phonecaster.app

import android.content.res.Configuration
import android.net.Uri
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface as MaterialSurface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.phonecaster.app.cast.CastDevice
import com.phonecaster.app.stage.PageInput

object CastTags {
  const val URL = "url"
  const val HOST = "host"
  const val START = "start"
  const val PHOTOS = "photos"
  const val SHARED_PHOTOS = "sharedPhotos"
  const val STOP = "stop"
  const val STATUS = "status"
  const val PREVIEW = "preview"
  const val BACK = "back"
  const val FULLSCREEN = "fullscreen"
  const val PREVIOUS = "previous"
  const val NEXT = "next"
  const val TYPE = "type"
  const val INPUT = "input"
  const val FILL = "fill"
  const val FILL_AND_ENTER = "fillAndEnter"
}

/** What is filled in before casting. Other apps can add an address or photos by sharing them. */
@Stable
class CastForm(url: String = "", host: String = "") {
  var url by mutableStateOf(url)
  var host by mutableStateOf(host)
  var sharedPhotos by mutableStateOf(emptyList<Uri>())
  var isReceivingPhotos by mutableStateOf(false)
}

/** What the user can do on [CastScreen]. */
class CastActions(
  val castPage: (url: String, host: String) -> Unit = { _, _ -> },
  val castPhotos: (host: String) -> Unit = {},
  val castSharedPhotos: () -> Unit = {},
  val stop: () -> Unit = {},
  val touch: (event: MotionEvent, width: Int, height: Int) -> Unit = { _, _, _ -> },
  val tap: () -> Unit = {},
  val startTyping: () -> Unit = {},
  val type: (text: String, thenEnter: Boolean) -> Unit = { _, _ -> },
  val cancelTyping: () -> Unit = {},
  val back: () -> Unit = {},
  val toggleFullscreen: () -> Unit = {},
  val movePhoto: (step: Int) -> Unit = {},
  val attachPreview: (Surface) -> Unit = {},
  val detachPreview: (Surface) -> Unit = {},
)

@Composable
fun CastScreen(state: CastState, devices: List<CastDevice>, form: CastForm, actions: CastActions) {
  MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
    MaterialSurface(Modifier.fillMaxSize()) {
      if (state is CastState.Casting) {
        CastingScreen(state, actions)
        state.input?.let { InputDialog(it, actions) }
      } else {
        SetupScreen(state, devices, form, actions)
      }
    }
  }
}

@Composable
private fun SetupScreen(
  state: CastState,
  devices: List<CastDevice>,
  form: CastForm,
  actions: CastActions,
) {
  val url = form.url
  val host = form.host
  val address = normalizeUrl(url)
  val isConnecting = state is CastState.Connecting
  Column(
    modifier = Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("PhoneCaster", style = MaterialTheme.typography.headlineSmall)
    Text(if (devices.isEmpty()) "正在查找 Chromecast…" else "选择 Chromecast")
    devices.forEach { device ->
      FilterChip(
        selected = host == device.address,
        onClick = { form.host = device.address },
        label = { Text(device.name) },
        enabled = !isConnecting,
      )
    }
    OutlinedTextField(
      value = host,
      onValueChange = { form.host = it.trim() },
      label = { Text("Chromecast 的 IP 地址") },
      supportingText = { Text("找不到设备时可以手动填写") },
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
      singleLine = true,
      enabled = !isConnecting,
      modifier = Modifier.fillMaxWidth().testTag(CastTags.HOST),
    )
    if (form.isReceivingPhotos) {
      Text("正在接收图片…")
    } else if (form.sharedPhotos.isNotEmpty()) {
      Button(
        onClick = actions.castSharedPhotos,
        enabled = !isConnecting && host.isNotBlank(),
        modifier = Modifier.fillMaxWidth().testTag(CastTags.SHARED_PHOTOS),
      ) {
        Text("投分享来的 ${form.sharedPhotos.size} 张图片")
      }
    }
    OutlinedTextField(
      value = url,
      onValueChange = { form.url = it },
      label = { Text("网址") },
      isError = url.isNotBlank() && address == null,
      supportingText = { if (url.isNotBlank() && address == null) Text("这不是有效的网址") },
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
      singleLine = true,
      enabled = !isConnecting,
      modifier = Modifier.fillMaxWidth().testTag(CastTags.URL),
    )
    if (isConnecting) {
      Button(onClick = actions.stop, modifier = Modifier.fillMaxWidth().testTag(CastTags.STOP)) { Text("取消") }
    } else {
      Button(
        onClick = { address?.let { actions.castPage(it, host) } },
        enabled = address != null && host.isNotBlank(),
        modifier = Modifier.fillMaxWidth().testTag(CastTags.START),
      ) {
        Text("投这个网页")
      }
      OutlinedButton(
        onClick = { actions.castPhotos(host) },
        enabled = host.isNotBlank(),
        modifier = Modifier.fillMaxWidth().testTag(CastTags.PHOTOS),
      ) {
        Text("选手机图片来投")
      }
    }
    Text(statusText(state), modifier = Modifier.testTag(CastTags.STATUS))
    Text(
      "投网页时，系统会问是否允许录制或投放。允许后，网页的声音才会到电视上；app 只录自己播放的声音。",
      style = MaterialTheme.typography.bodySmall,
    )
  }
}

@Composable
private fun CastingScreen(state: CastState.Casting, actions: CastActions) {
  if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
    Row(
      modifier = Modifier.safeDrawingPadding().fillMaxSize().padding(8.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Preview(actions, Modifier.weight(1f, fill = false).aspectRatio(16f / 9f))
      Column(
        Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).weight(0.3f),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Controls(state, actions, Modifier.fillMaxWidth())
        StatusAndStop(state, actions)
      }
    }
  } else {
    Column(
      modifier = Modifier.safeDrawingPadding().fillMaxSize().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Preview(actions, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Controls(state, actions, Modifier.weight(1f))
      }
      if (state.photo == null) {
        Text("在画面上点按、滑动，就是在操作电视上的网页；点输入框就能打字。手机横过来，画面会更大。", style = MaterialTheme.typography.bodySmall)
      }
      StatusAndStop(state, actions)
    }
  }
}

@Composable
private fun Controls(state: CastState.Casting, actions: CastActions, modifier: Modifier) {
  val photo = state.photo
  if (photo == null) {
    OutlinedButton(onClick = actions.back, modifier = modifier.testTag(CastTags.BACK)) { Text("后退") }
    OutlinedButton(onClick = actions.toggleFullscreen, modifier = modifier.testTag(CastTags.FULLSCREEN)) {
      Text("视频全屏")
    }
    OutlinedButton(onClick = actions.startTyping, modifier = modifier.testTag(CastTags.TYPE)) { Text("打字") }
  } else {
    OutlinedButton(
      onClick = { actions.movePhoto(-1) },
      enabled = photo.first > 1,
      modifier = modifier.testTag(CastTags.PREVIOUS),
    ) {
      Text("上一张")
    }
    OutlinedButton(
      onClick = { actions.movePhoto(1) },
      enabled = photo.first < photo.second,
      modifier = modifier.testTag(CastTags.NEXT),
    ) {
      Text("下一张")
    }
  }
}

/** Types with the phone's own keyboard; the text goes to the page when the user confirms. */
@Composable
private fun InputDialog(input: PageInput, actions: CastActions) {
  var value by remember(input) { mutableStateOf(TextFieldValue(input.text, TextRange(input.text.length))) }
  val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
  val buttons: @Composable () -> Unit = {
    TextButton(onClick = { actions.type(value.text, false) }, modifier = Modifier.testTag(CastTags.FILL)) {
      Text("只填入")
    }
    TextButton(onClick = { actions.type(value.text, true) }, modifier = Modifier.testTag(CastTags.FILL_AND_ENTER)) {
      Text("填入并回车")
    }
  }
  Dialog(actions.cancelTyping, DialogProperties(usePlatformDefaultWidth = !isLandscape)) {
    MaterialSurface(
      modifier = if (isLandscape) Modifier.fillMaxWidth(0.8f) else Modifier.fillMaxWidth(),
      shape = MaterialTheme.shapes.extraLarge,
      tonalElevation = 6.dp,
    ) {
      // In landscape the keyboard leaves room for a single line only.
      if (isLandscape) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
          InputField(input, value, { value = it }, actions, maxLines = 2, Modifier.weight(1f))
          buttons()
        }
      } else {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
          InputField(input, value, { value = it }, actions, maxLines = 4, Modifier.fillMaxWidth())
          Row(Modifier.align(Alignment.End)) { buttons() }
        }
      }
    }
  }
}

@Composable
private fun InputField(
  input: PageInput,
  value: TextFieldValue,
  onValueChange: (TextFieldValue) -> Unit,
  actions: CastActions,
  maxLines: Int,
  modifier: Modifier,
) {
  val focus = remember { FocusRequester() }
  OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(input.hint.ifBlank { if (input.isSecret) "密码" else "要输入的文字" }) },
    visualTransformation = if (input.isSecret) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions =
      KeyboardOptions(
        keyboardType = if (input.isSecret) KeyboardType.Password else KeyboardType.Text,
        imeAction = if (input.isMultiline) ImeAction.Default else ImeAction.Go,
      ),
    keyboardActions = KeyboardActions(onGo = { actions.type(value.text, true) }),
    singleLine = !input.isMultiline,
    maxLines = if (input.isMultiline) maxLines else 1,
    modifier = modifier.focusRequester(focus).testTag(CastTags.INPUT),
  )
  LaunchedEffect(input) { focus.requestFocus() }
}

@Composable
private fun StatusAndStop(state: CastState.Casting, actions: CastActions) {
  Text(statusText(state), modifier = Modifier.testTag(CastTags.STATUS))
  Button(onClick = actions.stop, modifier = Modifier.fillMaxWidth().testTag(CastTags.STOP)) { Text("停止投屏") }
}

/** Shows what the TV shows; touches go to the page. */
@Composable
private fun Preview(actions: CastActions, modifier: Modifier) {
  AndroidView(
    modifier = modifier.testTag(CastTags.PREVIEW),
    factory = { context ->
      SurfaceView(context).apply {
        contentDescription = "电视画面"
        holder.addCallback(
          object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = actions.attachPreview(holder.surface)

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) = actions.detachPreview(holder.surface)
          }
        )
        val taps =
          GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
              override fun onDown(event: MotionEvent) = true

              override fun onSingleTapUp(event: MotionEvent): Boolean {
                actions.tap()
                return true
              }
            },
          )
        setOnTouchListener { view, event ->
          view.parent.requestDisallowInterceptTouchEvent(true)
          actions.touch(event, view.width, view.height)
          taps.onTouchEvent(event)
          if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
          true
        }
      }
    },
  )
}

fun statusText(state: CastState): String =
  when (state) {
    CastState.Idle -> "还没开始"
    CastState.Connecting -> "正在连接…"
    is CastState.Failed -> state.reason
    is CastState.Casting ->
      listOfNotNull(
          state.photo?.let { (position, count) -> "正在投第 $position 张图片，共 $count 张" }
            ?: if (state.hasSound) "正在投网页，声音在电视上" else "正在投网页，声音在手机上",
          "电视已收到 ${state.framesAcknowledged} 帧",
          state.notice,
        )
        .joinToString("\n")
  }
