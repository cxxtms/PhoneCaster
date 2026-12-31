package com.phonecaster.app

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Serves two pages on this device only, and records what happens on them. */
class TestPages : AutoCloseable {
  private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
  val events = CopyOnWriteArrayList<String>()
  val url = "http://127.0.0.1:${server.localPort}/first"
  val secondUrl = "http://127.0.0.1:${server.localPort}/second"
  val formUrl = "http://127.0.0.1:${server.localPort}/form"

  init {
    thread(isDaemon = true) {
      while (!server.isClosed) {
        val client = runCatching { server.accept() }.getOrNull() ?: break
        client.use { connection ->
          val request = connection.getInputStream().bufferedReader()
          val path = request.readLine()?.split(' ')?.getOrNull(1).orEmpty()
          while (!request.readLine().isNullOrEmpty()) Unit
          val body =
            when {
              path.startsWith("/event?") -> "".also { events += URLDecoder.decode(path.removePrefix("/event?"), "UTF-8") }
              path == "/first" -> FIRST_PAGE
              path == "/second" -> SECOND_PAGE
              path == "/form" -> FORM_PAGE.replace("PORT", server.localPort.toString())
              path == "/inner" -> INNER_PAGE
              else -> ""
            }.toByteArray()
          val head =
            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n" +
              "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
          connection.getOutputStream().apply {
            write(head.toByteArray() + body)
            flush()
          }
        }
      }
    }
  }

  override fun close() = server.close()

  private companion object {
    // 1280 by 720 CSS pixels: button top left, link top right, video bottom left, flash bottom right.
    // Once a second the flash turns white and a 1 kHz tone plays, both for 150 ms.
    val FIRST_PAGE =
      """
      <!doctype html><title>first</title>
      <style>
        body { margin: 0; background: #000; font: 48px sans-serif; }
        body > * { position: absolute; box-sizing: border-box; width: 640px; height: 360px; }
        a { left: 640px; background: #046; color: #fff; }
        video { top: 360px; background: #420; }
        #flash { left: 640px; top: 360px; }
      </style>
      <button>点我</button><a href="/second">第二页</a><video controls></video><div id="flash"></div>
      <script>
        const report = (name) => fetch("/event?" + name);
        addEventListener("pageshow", () => report("first"));
        document.querySelector("button").onclick = () => report("tap");
        document.onfullscreenchange = () => report(document.fullscreenElement ? "full-" + document.fullscreenElement.tagName : "windowed");
        const audio = new AudioContext();
        const flash = document.querySelector("#flash");
        let last = Math.floor(performance.now() / 1000);
        const tick = () => {
          const now = performance.now();
          if (Math.floor(now / 1000) !== last) {
            last = Math.floor(now / 1000);
            const tone = new OscillatorNode(audio, { frequency: 1000 });
            tone.connect(new GainNode(audio, { gain: 0.3 })).connect(audio.destination);
            tone.start();
            tone.stop(audio.currentTime + 0.15);
          }
          flash.style.background = now % 1000 < 150 ? "#fff" : "#000";
          requestAnimationFrame(tick);
        };
        tick();
        setTimeout(() => report("latency-" + Math.round((audio.baseLatency + audio.outputLatency) * 1000)), 5000);
      </script>
      """
        .trimIndent()

    // Search field top left, password top right, rich text bottom left, frame bottom right.
    val FORM_PAGE =
      """
      <!doctype html><title>form</title>
      <style>
        body { margin: 0; font: 48px sans-serif; }
        body > * { position: absolute; box-sizing: border-box; width: 640px; height: 360px; border: 4px solid #888; }
        form > input { width: 100%; height: 100%; box-sizing: border-box; font: inherit; }
      </style>
      <form><input value="old text" placeholder="搜索"></form>
      <input type="password" style="left: 640px">
      <div contenteditable style="top: 360px"></div>
      <iframe src="http://localhost:PORT/inner" style="left: 640px; top: 360px"></iframe>
      <script>
        const report = (name, value) => fetch("/event?" + encodeURIComponent(name + "-" + value));
        const [search, password] = document.querySelectorAll("input");
        const rich = document.querySelector("[contenteditable]");
        search.oninput = () => report("search", search.value);
        password.oninput = () => report("password", password.value);
        rich.oninput = () => report("rich", rich.innerText);
        document.forms[0].onsubmit = (event) => { event.preventDefault(); report("submit", search.value); };
        fetch("/event?form");
      </script>
      """
        .trimIndent()

    const val INNER_PAGE =
      """<!doctype html><title>inner</title><input style="font:48px sans-serif;width:560px;height:260px"
      oninput="fetch('/event?' + encodeURIComponent('inner-' + this.value))"><script>fetch("/event?inner")</script>"""

    const val SECOND_PAGE =
      """<!doctype html><title>second</title><body style="background:#060"><script>fetch("/event?second")</script>"""
  }
}
