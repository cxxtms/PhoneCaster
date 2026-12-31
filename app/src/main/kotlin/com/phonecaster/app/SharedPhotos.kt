package com.phonecaster.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Temporary copies of photos shared by other apps. The right to read the originals ends when this
 * app's screen is closed, but a cast goes on after that.
 */
class SharedPhotos(private val context: Context) {
  private val folder = File(context.cacheDir, "shared-photos")
  private val mainThread = Handler(Looper.getMainLooper())
  private val worker = Executors.newSingleThreadExecutor()

  init {
    // Left over from the last time the app ran.
    worker.execute { folder.deleteRecursively() }
  }

  /** Calls [onDone] on the main thread with the copies, leaving out photos that cannot be read. */
  fun copy(originals: List<Uri>, onDone: (List<Uri>) -> Unit) {
    worker.execute {
      val target = File(folder, UUID.randomUUID().toString()).apply { mkdirs() }
      val copies =
        originals.mapIndexedNotNull { index, original ->
          val file = File(target, index.toString())
          runCatching {
              context.contentResolver.openInputStream(original)!!.use { input ->
                file.outputStream().use(input::copyTo)
              }
              Uri.fromFile(file)
            }
            .getOrNull()
        }
      mainThread.post { onDone(copies) }
    }
  }

  /** Deletes earlier copies. [photos] is a non-empty result of [copy]. */
  fun keepOnly(photos: List<Uri>) {
    val current = File(photos.first().path!!).parentFile
    worker.execute { folder.listFiles()?.filter { it != current }?.forEach(File::deleteRecursively) }
  }
}
