plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "com.phonecaster.app"
  compileSdk = 36
  defaultConfig {
    applicationId = "com.phonecaster.app"
    minSdk = 29
    targetSdk = 36
    versionCode = 4
    versionName = "0.4"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Release signing: the keystore and passwords live in ~/.gradle/gradle.properties
  // (HEALTHANALYZER_STORE_FILE, _STORE_PASSWORD, _KEY_ALIAS, _KEY_PASSWORD), never in this project.
  // The same key signs all my apps.
  val storeFilePath = providers.gradleProperty("HEALTHANALYZER_STORE_FILE").orNull
  signingConfigs {
    if (storeFilePath != null) {
      create("release") {
        storeFile = file(storeFilePath.replaceFirst("~", System.getProperty("user.home")))
        storePassword = providers.gradleProperty("HEALTHANALYZER_STORE_PASSWORD").get()
        keyAlias = providers.gradleProperty("HEALTHANALYZER_KEY_ALIAS").get()
        keyPassword = providers.gradleProperty("HEALTHANALYZER_KEY_PASSWORD").get()
      }
    }
  }

  buildTypes {
    debug {
      // Own package (.dev) so debug installs next to the release app (separate data and signature).
      applicationIdSuffix = ".dev"
      versionNameSuffix = "-dev"
    }
    release {
      isMinifyEnabled = false
      // Without the properties (e.g. another machine) the release build is left unsigned.
      signingConfig = signingConfigs.findByName("release")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    aidl = false
    buildConfig = false
    shaders = false
  }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)


  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

}
