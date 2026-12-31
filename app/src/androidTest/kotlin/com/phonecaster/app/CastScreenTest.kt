package com.phonecaster.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.phonecaster.app.cast.CastDevice
import com.phonecaster.app.stage.PageInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The screen on its own: no network and no Chromecast. */
class CastScreenTest {
  @get:Rule val compose = createComposeRule()

  @Test
  fun startNeedsAValidAddressAndADevice() {
    val started = ArrayList<Pair<String, String>>()
    val photoHosts = ArrayList<String>()
    compose.setContent {
      CastScreen(
        state = CastState.Idle,
        devices = listOf(CastDevice("Test TV", "192.0.2.7")),
        form = CastForm(),
        actions = CastActions(castPage = { url, host -> started += url to host }, castPhotos = photoHosts::add),
      )
    }
    compose.onNodeWithTag(CastTags.START).assertIsNotEnabled()

    compose.onNodeWithTag(CastTags.URL).performTextInput("not an address")
    compose.onNodeWithText("这不是有效的网址").assertIsDisplayed()

    compose.onNodeWithTag(CastTags.URL).performTextReplacement("example.com/video")
    compose.onNodeWithTag(CastTags.START).assertIsNotEnabled()

    compose.onNodeWithText("Test TV").performClick()
    compose.onNodeWithTag(CastTags.HOST).assertTextContains("192.0.2.7")
    compose.onNodeWithTag(CastTags.START).performScrollTo().assertIsEnabled().performClick()
    compose.onNodeWithTag(CastTags.PHOTOS).performScrollTo().performClick()
    assertEquals(listOf("192.0.2.7"), photoHosts)
    assertEquals(listOf("https://example.com/video" to "192.0.2.7"), started)
  }

  @Test
  fun failureIsShownAndCanBeRetried() {
    compose.setContent {
      CastScreen(CastState.Failed("连不上 Chromecast：timeout"), emptyList(), CastForm(), CastActions())
    }
    compose.onNodeWithTag(CastTags.STATUS).assertTextContains("连不上 Chromecast：timeout")
    compose.onNodeWithTag(CastTags.START).assertIsDisplayed()
  }

  @Test
  fun photoButtonsStopAtTheFirstAndLastPhoto() {
    var photo by mutableStateOf(1 to 2)
    compose.setContent {
      CastScreen(
        CastState.Casting(photo = photo),
        emptyList(),
        CastForm(),
        CastActions(movePhoto = { step -> photo = photo.first + step to photo.second }),
      )
    }
    compose.onNodeWithTag(CastTags.PREVIOUS).assertIsNotEnabled()
    compose.onNodeWithTag(CastTags.NEXT).assertIsEnabled().performClick()
    compose.onNodeWithTag(CastTags.NEXT).assertIsNotEnabled()
    compose.onNodeWithTag(CastTags.PREVIOUS).assertIsEnabled()
    compose.onNodeWithTag(CastTags.STATUS).assertTextContains("正在投第 2 张图片，共 2 张", substring = true)
  }

  @Test
  fun typedTextIsSentWithOrWithoutEnter() {
    val typed = ArrayList<Pair<String, Boolean>>()
    var input by mutableStateOf<PageInput?>(PageInput(text = "旧内容", hint = "搜索"))
    compose.setContent {
      CastScreen(
        CastState.Casting(input = input),
        emptyList(),
        CastForm(),
        CastActions(
          type = { text, thenEnter ->
            typed += text to thenEnter
            input = null
          }
        ),
      )
    }
    compose.onNodeWithTag(CastTags.INPUT).assertTextContains("旧内容").performTextReplacement("你好")
    compose.onNodeWithTag(CastTags.FILL).performClick()
    compose.onNodeWithTag(CastTags.INPUT).assertDoesNotExist()

    input = PageInput(isSecret = true)
    compose.onNodeWithTag(CastTags.INPUT).performTextReplacement("test-only")
    compose.onNodeWithTag(CastTags.INPUT).assertTextContains("•••••••••")
    compose.onNodeWithTag(CastTags.FILL_AND_ENTER).performClick()
    assertEquals(listOf("你好" to false, "test-only" to true), typed)
  }
}
