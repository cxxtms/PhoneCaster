package com.phonecaster.app.stage

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject

/** The text field that has the focus on the page. */
data class PageInput(
  val text: String = "",
  val hint: String = "",
  val isSecret: Boolean = false,
  val isMultiline: Boolean = false,
)

enum class TypingResult {
  DONE,
  /** The field is no longer focused, or refused the text. */
  FAILED,
  /** The field is inside a page from another site, which only takes what a plain keyboard can type. */
  LATIN_ONLY,
}

/** A web page, laid out as on a desktop computer. */
class WebContent(private val url: String) : ScreenContent {
  private var webView: WebView? = null
  private var fullscreen: FullscreenClient? = null

  @SuppressLint("SetJavaScriptEnabled")
  override fun createView(context: Context): View {
    val root = FrameLayout(context)
    val webView = WebView(context)
    val fullscreen = FullscreenClient(root)
    this.webView = webView
    this.fullscreen = fullscreen
    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      mediaPlaybackRequiresUserGesture = false
      useWideViewPort = true
      loadWithOverviewMode = true
      allowFileAccess = false
      allowContentAccess = false
      mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
      userAgentString = desktopUserAgent(userAgentString)
    }
    webView.webViewClient = WebOnlyClient()
    webView.webChromeClient = fullscreen
    root.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    webView.loadUrl(url)
    return root
  }

  /** Leaves full screen first, then goes back one page. */
  fun back() {
    val webView = webView ?: return
    if (fullscreen?.isActive == true) webView.evaluateJavascript(EXIT_FULLSCREEN, null)
    else if (webView.canGoBack()) webView.goBack()
  }

  /** Makes the page's largest video fill the screen, or undoes that. */
  fun toggleFullscreen(onNoVideo: () -> Unit) {
    val webView = webView ?: return
    if (fullscreen?.isActive == true) {
      webView.evaluateJavascript(EXIT_FULLSCREEN, null)
      return
    }
    // Pages may only go full screen right after user input; the button press stands for that input.
    webView.requestFocus()
    press(webView, KeyEvent.KEYCODE_F12)
    webView.evaluateJavascript(ENTER_FULLSCREEN) { result -> if (result == "false") onNoVideo() }
  }

  fun open(address: String) {
    webView?.loadUrl(address)
  }

  /** Reports the focused text field, or null when there is none. */
  fun findInput(onResult: (PageInput?) -> Unit) {
    val webView = webView ?: return onResult(null)
    webView.evaluateJavascript(script("return describe(element);")) { result ->
      val found = result?.takeIf { it.startsWith("{") }?.let(::JSONObject)
      onResult(
        when {
          found == null -> null
          // The page cannot look into a frame from another site, but the WebView knows what is focused.
          found.optBoolean("frame") -> if (webView.onCheckIsTextEditor()) PageInput() else null
          else ->
            PageInput(
              text = found.optString("text"),
              hint = found.optString("hint"),
              isSecret = found.optBoolean("secret"),
              isMultiline = found.optBoolean("multiline"),
            )
        }
      )
    }
  }

  /** Replaces what is in the focused text field, then presses Enter if [thenEnter]. */
  fun type(text: String, thenEnter: Boolean, onResult: (TypingResult) -> Unit) {
    val webView = webView ?: return onResult(TypingResult.FAILED)
    val insert =
      """
      const text = ${JSONObject.quote(text)};
      const field = describe(element);
      if (!field) return "failed";
      if (field.frame) return "frame";
      if (!element.isContentEditable) element.select();
      const done = element.ownerDocument.execCommand(text ? "insertText" : "delete", false, text);
      return done || !text ? "done" : "failed";
      """
    webView.evaluateJavascript(script(insert)) { reply ->
      val result =
        when (reply) {
          "\"done\"" -> TypingResult.DONE
          "\"frame\"" -> pressKeys(webView, text)
          else -> TypingResult.FAILED
        }
      if (result == TypingResult.DONE && thenEnter) {
        press(webView, KeyEvent.KEYCODE_ENTER)
      }
      onResult(result)
    }
  }

  private fun pressKeys(webView: WebView, text: String): TypingResult {
    if (text.isEmpty()) return TypingResult.DONE
    val keys = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
    keys?.forEach(webView::dispatchKeyEvent) ?: return TypingResult.LATIN_ONLY
    return TypingResult.DONE
  }

  private fun press(webView: WebView, keyCode: Int) {
    val now = SystemClock.uptimeMillis()
    webView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
    webView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
  }

  override fun release() {
    webView?.apply {
      stopLoading()
      loadUrl("about:blank")
      destroy()
    }
    webView = null
  }

  /** Pages may not open other apps from the hidden screen. */
  private class WebOnlyClient : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
      request.url.scheme !in setOf("http", "https")
  }

  /** Puts a page's full-screen element over the whole virtual screen. */
  private class FullscreenClient(private val root: FrameLayout) : WebChromeClient() {
    private var fullscreenView: View? = null

    val isActive: Boolean
      get() = fullscreenView != null

    override fun onShowCustomView(view: View, callback: CustomViewCallback) {
      onHideCustomView()
      fullscreenView = view
      root.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    override fun onHideCustomView() {
      fullscreenView?.let(root::removeView)
      fullscreenView = null
    }
  }

  private companion object {
    const val EXIT_FULLSCREEN = "document.exitFullscreen()"

    /** Runs [body] with the focused element and a function that describes it if it takes text. */
    fun script(body: String) =
      """
      (() => {
        const textTypes = ["text", "search", "url", "email", "tel", "number", "password"];
        const describe = (element) => {
          if (!element) return null;
          if (element.tagName === "IFRAME") return { frame: true };
          const isArea = element.tagName === "TEXTAREA";
          if (isArea || (element.tagName === "INPUT" && textTypes.includes(element.type))) {
            if (element.readOnly || element.disabled) return null;
            const secret = element.type === "password";
            const hint = element.placeholder || element.getAttribute("aria-label") || "";
            return { text: secret ? "" : element.value, hint, secret, multiline: isArea };
          }
          return element.isContentEditable ? { text: "", hint: "", multiline: true } : null;
        };
        let element = document.activeElement;
        for (let inner = element; inner; ) {
          element = inner;
          inner = element.shadowRoot?.activeElement || element.contentDocument?.activeElement;
        }
        $body
      })()
      """
        .trimIndent()

    // Players embedded from another site sit in an iframe, whose inside is off limits to this script.
    val ENTER_FULLSCREEN =
      """
      (() => {
        const area = (element) => {
          const box = element.getBoundingClientRect();
          return getComputedStyle(element).visibility === "hidden" ? 0 : box.width * box.height;
        };
        const largest = (selector) =>
          [...document.querySelectorAll(selector)]
            .filter((element) => area(element) > 20000)
            .sort((first, second) => area(second) - area(first))[0];
        const player = largest("video") || largest("iframe");
        if (!player) return false;
        player.requestFullscreen().catch(() => {});
        return true;
      })()
      """
        .trimIndent()
  }
}

/** Turns the WebView's user agent into that of desktop Chrome, so that sites send desktop pages. */
internal fun desktopUserAgent(mobileUserAgent: String): String {
  val version = Regex("Chrome/([0-9.]+)").find(mobileUserAgent)?.groupValues?.get(1) ?: "140.0.0.0"
  return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
    "Chrome/$version Safari/537.36"
}
