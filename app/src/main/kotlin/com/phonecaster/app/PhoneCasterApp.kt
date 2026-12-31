package com.phonecaster.app

import android.app.Application

/** Owns the cast, so that it outlives the app's screen while the user is in another app. */
class PhoneCasterApp : Application() {
  val controller by lazy { CastController(this) }
  val sharedPhotos by lazy { SharedPhotos(this) }
}
