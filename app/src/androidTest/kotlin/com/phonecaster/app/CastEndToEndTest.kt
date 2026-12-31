package com.phonecaster.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Casts through the whole app. Runs only with the instrumentation argument castHost, because it
 * needs a receiver: tools/fake_receiver.py on the Mac, or a Chromecast.
 */
class CastEndToEndTest {
  @get:Rule val compose = createAndroidComposeRule<MainActivity>()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val automation = instrumentation.uiAutomation
  private val context = instrumentation.targetContext
  private val controller = (context.applicationContext as PhoneCasterApp).controller
  private val castHost = InstrumentationRegistry.getArguments().getString("castHost").orEmpty()

  private var silence: AudioTrack? = null

  @Before
  fun allowEverythingTheUserWouldAllow() {
    assumeTrue("needs castHost", castHost.isNotEmpty())
    automation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= 33) {
      automation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }
    shell("appops set ${context.packageName} PROJECT_MEDIA allow")
    silence = playSilence()
  }

  @After
  fun leaveNothingRunning() {
    silence?.release()
    automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
    instrumentation.runOnMainSync { controller.stop() }
    shell("appops set ${context.packageName} PROJECT_MEDIA default")
  }

  @Test
  fun pageWithSoundCanBeOperatedAndKeepsCastingInTheBackground() {
    val audioManager = context.getSystemService(AudioManager::class.java)
    TestPages().use { pages ->
      castPage(pages.url)

      waitForEvent(pages, "first", 1)
      waitUntil("sound on the TV") { casting()?.hasSound == true }
      assertTrue("the phone itself is silent", audioManager.isStreamMute(AudioManager.STREAM_MUSIC))
      Thread.sleep(8_000)
      screenshot("portrait.png")

      compose.onNodeWithTag(CastTags.PREVIEW).performTouchInput { click(Offset(width * 0.25f, height * 0.25f)) }
      waitForEvent(pages, "tap", 1)

      compose.onNodeWithTag(CastTags.FULLSCREEN).performClick()
      waitForEvent(pages, "full-VIDEO", 1)
      compose.onNodeWithTag(CastTags.FULLSCREEN).performClick()
      waitForEvent(pages, "windowed", 1)

      compose.onNodeWithTag(CastTags.PREVIEW).performTouchInput { click(Offset(width * 0.75f, height * 0.25f)) }
      waitForEvent(pages, "second", 1)
      compose.onNodeWithTag(CastTags.BACK).performClick()
      waitForEvent(pages, "first", 2)

      automation.setRotation(UiAutomation.ROTATION_FREEZE_90)
      Thread.sleep(2_000)
      screenshot("landscape.png")
      automation.setRotation(UiAutomation.ROTATION_FREEZE_0)

      keepsCastingInTheBackground()
      assertTrue("still with sound", casting()?.hasSound == true)
      Log.i("CastTest", "page events ${pages.events}")
    }
    instrumentation.runOnMainSync { controller.stop() }
    assertEquals(CastState.Idle, controller.state)
    assertFalse("the phone has its sound back", audioManager.isStreamMute(AudioManager.STREAM_MUSIC))
  }

  @Test
  fun photosCanBeChangedAndKeepCastingInTheBackground() {
    val photos =
      listOf(photo("red.png", Color.RED, 600, 1200), photo("blue.png", Color.BLUE, 4000, 1000), Uri.parse("file:///missing.png"))
    instrumentation.runOnMainSync { controller.start(CastSource.Photos(photos), castHost, soundConsent = null) }
    waitUntil("first photo") { (casting()?.framesAcknowledged ?: 0) > 20 }
    compose.onNodeWithTag(CastTags.NEXT).performClick()
    assertEquals(2 to 3, casting()?.photo)
    keepsCastingInTheBackground()

    // From another app the notification still works; here the same change goes straight to the controller.
    instrumentation.runOnMainSync { controller.movePhoto(1) }
    waitUntil("a message about the unreadable photo") { casting()?.notice == "这张图片打不开" }
  }

  @Test
  fun photosKeepCastingWithTheScreenOff() {
    val photos = listOf(photo("red.png", Color.RED, 600, 1200))
    instrumentation.runOnMainSync { controller.start(CastSource.Photos(photos), castHost, soundConsent = null) }
    waitUntil("the photo") { (casting()?.framesAcknowledged ?: 0) > 20 }
    keepsCastingWithTheScreenOff()
  }

  @Test
  fun pageKeepsCastingWithTheScreenOff() {
    val audioManager = context.getSystemService(AudioManager::class.java)
    TestPages().use { pages ->
      castPage(pages.url)
      waitUntil("sound on the TV") { casting()?.hasSound == true }
      waitUntil("pictures") { (casting()?.framesAcknowledged ?: 0) > 20 }
      keepsCastingWithTheScreenOff()
      // Android may take the recording permission back when the phone locks.
      assertEquals(casting()?.hasSound, audioManager.isStreamMute(AudioManager.STREAM_MUSIC))
    }
  }

  @Test
  fun textCanBeTypedIntoThePage() {
    TestPages().use { pages ->
      castPage(pages.formUrl)
      waitForEvent(pages, "form", 1)
      waitForEvent(pages, "inner", 1)
      compose.onNodeWithTag(CastTags.TYPE).performClick()
      waitUntil("a hint to tap a field first") { casting()?.notice?.contains("点一下") == true }

      tapField(0.25f, 0.25f)
      compose.onNodeWithTag(CastTags.INPUT).assertTextContains("old text").performTextReplacement("你好 world \"'\\")
      screenshot("typing.png")
      compose.onNodeWithTag(CastTags.FILL).performClick()
      waitForEvent(pages, "search-你好 world \"'\\", 1)

      compose.onNodeWithTag(CastTags.TYPE).performClick()
      waitUntil("the search field") { casting()?.input != null }
      compose.onNodeWithTag(CastTags.INPUT).assertTextContains("你好 world \"'\\").performTextReplacement("第二次")
      compose.onNodeWithTag(CastTags.FILL_AND_ENTER).performClick()
      waitForEvent(pages, "submit-第二次", 1)

      tapField(0.75f, 0.25f)
      assertTrue("password is hidden", casting()?.input?.isSecret == true)
      compose.onNodeWithTag(CastTags.INPUT).performTextReplacement("test-only")
      compose.onNodeWithTag(CastTags.FILL).performClick()
      waitForEvent(pages, "password-test-only", 1)

      tapField(0.25f, 0.75f)
      compose.onNodeWithTag(CastTags.INPUT).performTextReplacement("富文本")
      compose.onNodeWithTag(CastTags.FILL).performClick()
      waitForEvent(pages, "rich-富文本", 1)

      tapField(0.75f, 0.65f)
      compose.onNodeWithTag(CastTags.INPUT).performTextReplacement("Abc 1@b.c")
      compose.onNodeWithTag(CastTags.FILL).performClick()
      waitForEvent(pages, "inner-Abc 1@b.c", 1)
      compose.onNodeWithTag(CastTags.TYPE).performClick()
      waitUntil("the field in the frame") { casting()?.input != null }
      compose.onNodeWithTag(CastTags.INPUT).performTextReplacement("中文")
      compose.onNodeWithTag(CastTags.FILL).performClick()
      waitUntil("a message about this field") { casting()?.notice?.contains("只能输入英文") == true }

      automation.setRotation(UiAutomation.ROTATION_FREEZE_90)
      Thread.sleep(1_500)
      tapField(0.25f, 0.25f)
      screenshot("typing-landscape.png")
    }
  }

  @Test
  fun sharedAddressIsFilledInAndReplacesTheCastPage() {
    val shares = Intent(Intent.ACTION_SEND).setType("text/plain")
    val offered = context.packageManager.queryIntentActivities(shares, 0).map { it.activityInfo.name }
    assertTrue("is in the share sheet", MainActivity::class.java.name in offered)
    val activity = compose.activity
    TestPages().use { pages ->
      share("标题 ${pages.url}")
      compose.onNodeWithTag(CastTags.HOST).performScrollTo().performTextReplacement(castHost)
      compose.onNodeWithTag(CastTags.URL).assertTextContains(pages.url)
      val before = controller.state
      assertFalse("nothing starts by itself: $before", before is CastState.Connecting || before is CastState.Casting)
      compose.onNodeWithTag(CastTags.START).performScrollTo().performClick()
      waitForEvent(pages, "first", 1)
      waitUntil("sound on the TV") { casting()?.hasSound == true }

      automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
      Thread.sleep(1_500)
      share(pages.secondUrl)
      waitForEvent(pages, "second", 1)
      assertTrue("the same cast goes on, with sound", casting()?.hasSound == true)
      waitUntil("the same screen is back") {
        activity.lifecycle.currentState == Lifecycle.State.RESUMED && activity.hasWindowFocus()
      }
      Thread.sleep(1_000)
    }
  }

  @Test
  fun photosSharedByAnotherAppOutliveTheScreen() {
    for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
      val offered = context.packageManager.queryIntentActivities(Intent(action).setType("image/jpeg"), 0)
      assertTrue("$action is in the share sheet", offered.any { it.activityInfo.name == MainActivity::class.java.name })
    }
    shareFromGallery("red", "missing", "blue")
    waitForNode(CastTags.SHARED_PHOTOS)
    compose.onNodeWithTag(CastTags.SHARED_PHOTOS).assertTextContains("投分享来的 2 张图片")
    val before = controller.state
    assertFalse("nothing starts by itself: $before", before is CastState.Connecting || before is CastState.Casting)
    screenshot("shared-photos.png")
    compose.onNodeWithTag(CastTags.HOST).performTextReplacement(castHost)
    compose.onNodeWithTag(CastTags.SHARED_PHOTOS).performClick()
    waitUntil("the first photo") { (casting()?.framesAcknowledged ?: 0) > 20 }
    assertEquals(1 to 2, casting()?.photo)

    // Once the screen is closed the original can no longer be read, but the cast must go on.
    instrumentation.runOnMainSync { compose.activity.finish() }
    val original = Uri.parse("content://${context.packageName}.test.gallery/blue")
    waitUntil("the end of the permission") {
      runCatching { context.contentResolver.openInputStream(original)?.close() }.exceptionOrNull() is SecurityException
    }
    instrumentation.runOnMainSync { controller.movePhoto(1) }
    Thread.sleep(2_000)
    assertEquals(2 to 2, casting()?.photo)
    assertEquals("the photo could be read", null, casting()?.notice)

    val framesBefore = casting()?.framesAcknowledged ?: 0
    shareFromGallery("green")
    waitUntil("the new photo") { casting()?.photo == 1 to 1 }
    Thread.sleep(2_000)
    assertEquals(null, casting()?.notice)
    assertTrue("the same cast goes on", (casting()?.framesAcknowledged ?: 0) > framesBefore)
    val folders = File(context.cacheDir, "shared-photos").listFiles().orEmpty()
    assertEquals("earlier copies are deleted", 1, folders.size)
  }

  @Test
  fun photosSharedDuringAPageWaitForTheirTurn() {
    TestPages().use { pages ->
      castPage(pages.secondUrl)
      waitForEvent(pages, "second", 1)
      shareFromGallery("red")
      Thread.sleep(2_000)
      assertTrue("the page stays", casting() != null && casting()?.photo == null)
      waitUntil("the app") { compose.activity.hasWindowFocus() }
      compose.onNodeWithTag(CastTags.STOP).performClick()
      waitForNode(CastTags.SHARED_PHOTOS)
      compose.onNodeWithTag(CastTags.SHARED_PHOTOS).assertTextContains("投分享来的 1 张图片")
    }
  }

  private fun shareFromGallery(vararg photos: String) =
    context.startActivity(
      Intent()
        .setClassName("${context.packageName}.test", "com.phonecaster.app.gallery.GalleryActivity")
        .putExtra("photos", photos)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )

  private fun waitForNode(tag: String) =
    compose.waitUntil(15_000) {
      compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }

  private fun castPage(url: String) {
    compose.onNodeWithTag(CastTags.HOST).performTextReplacement(castHost)
    compose.onNodeWithTag(CastTags.URL).performTextReplacement(url)
    compose.onNodeWithTag(CastTags.START).performScrollTo().performClick()
  }

  private fun tapField(horizontal: Float, vertical: Float) {
    waitUntil("no open field") { casting() != null && casting()?.input == null }
    compose.onNodeWithTag(CastTags.PREVIEW).performTouchInput { click(Offset(width * horizontal, height * vertical)) }
    waitUntil("the field at $horizontal, $vertical") { casting()?.input != null }
  }

  /** What the system does when the user picks this app in the browser's share sheet. */
  private fun share(text: String) =
    context.startActivity(
      Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .setClass(context, MainActivity::class.java)
        .putExtra(Intent.EXTRA_TEXT, text)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )

  /** The receiver's log must show that this session was stopped, although no stream was offered yet. */
  @Test
  fun cancellingWhileTheReceiverStarts() {
    instrumentation.runOnMainSync {
      controller.start(CastSource.Page("http://127.0.0.1:9/"), castHost, soundConsent = null)
    }
    Thread.sleep(700)
    assertEquals(CastState.Connecting, controller.state)
    instrumentation.runOnMainSync { controller.stop() }
    Thread.sleep(2_500)
    assertEquals(CastState.Idle, controller.state)
  }

  @Test
  fun unreachableDeviceIsReported() {
    instrumentation.runOnMainSync {
      controller.start(CastSource.Page("http://127.0.0.1:9/"), "127.0.0.1", soundConsent = null)
    }
    waitUntil("an error message") { controller.state is CastState.Failed }
  }

  @Test
  fun cancellingRightAwayIsSafe() {
    repeat(5) {
      instrumentation.runOnMainSync {
        controller.start(CastSource.Page("http://127.0.0.1:9/"), "127.0.0.1", soundConsent = null)
        controller.stop()
      }
      Thread.sleep(300)
    }
    assertEquals(CastState.Idle, controller.state)
  }

  private fun keepsCastingWithTheScreenOff() {
    try {
      shell("input keyevent KEYCODE_SLEEP")
      Thread.sleep(3_000)
      assertFalse("screen is off", context.getSystemService(PowerManager::class.java).isInteractive)
      val before = casting()?.framesAcknowledged ?: -1
      Thread.sleep(6_000)
      val after = casting()?.framesAcknowledged ?: -1
      Log.i("CastTest", "screen off: ${after - before} pictures in 6 s, state ${controller.state}")
      assertTrue("only ${after - before} pictures in 6 s with the screen off", after - before >= 20)
    } finally {
      shell("input keyevent KEYCODE_WAKEUP")
      shell("wm dismiss-keyguard")
    }
  }

  private fun keepsCastingInTheBackground() {
    automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    Thread.sleep(1_500)
    val before = casting()?.framesAcknowledged ?: -1
    Thread.sleep(5_000)
    val after = casting()?.framesAcknowledged ?: -1
    assertTrue("only ${after - before} pictures in 5 s in the background", after - before >= 20)
  }

  private fun casting() = controller.state as? CastState.Casting

  private fun waitForEvent(pages: TestPages, name: String, times: Int) =
    waitUntil("$name x$times, got ${pages.events}") { pages.events.count { it == name } >= times }

  private fun waitUntil(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 15_000
    while (!condition()) {
      assertTrue("Waited for $what; state ${controller.state}", System.currentTimeMillis() < deadline)
      Thread.sleep(50)
    }
  }

  private fun photo(name: String, color: Int, width: Int, height: Int): Uri {
    val file = File(context.cacheDir, name)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return Uri.fromFile(file)
  }

  private fun screenshot(name: String) {
    compose.waitForIdle()
    Thread.sleep(1_500)
    val file = File(context.getExternalFilesDir(null), name)
    file.outputStream().use { automation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** The emulator's video encoder has only been seen to keep up while something plays. */
  private fun playSilence(): AudioTrack {
    val samples = ShortArray(48_000)
    val format =
      AudioFormat.Builder()
        .setSampleRate(48_000)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()
    return AudioTrack.Builder()
      .setAudioFormat(format)
      .setTransferMode(AudioTrack.MODE_STATIC)
      .setBufferSizeInBytes(samples.size * 2)
      .build()
      .apply {
        write(samples, 0, samples.size)
        setLoopPoints(0, samples.size, -1)
        play()
      }
  }

  private fun shell(command: String) =
    ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
}
