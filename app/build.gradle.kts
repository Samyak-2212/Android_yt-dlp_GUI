import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.chaquopy)
}

android {
  namespace = "com.ytdlp.android"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.ytdlp.android"
    minSdk = 24
    targetSdk = 35
    versionCode = (findProperty("versionCode") as? String)?.toIntOrNull() ?: 1
    versionName = (findProperty("versionName") as? String)?.takeIf { it.isNotBlank() } ?: "pre_1"

    ndk {
      abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
    }
  }

  val keystoreProperties = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.isFile) {
      propsFile.inputStream().use(::load)
    }
  }
  val releaseStoreFile = keystoreProperties.getProperty("storeFile")
    ?: System.getenv("KEYSTORE_FILE")
  val releaseStorePassword = keystoreProperties.getProperty("storePassword")
    ?: System.getenv("KEYSTORE_PASSWORD")
  val releaseKeyAlias = keystoreProperties.getProperty("keyAlias")
    ?: System.getenv("KEY_ALIAS")
  val releaseKeyPassword = keystoreProperties.getProperty("keyPassword")
    ?: System.getenv("KEY_PASSWORD")

  val hasReleaseSigning = !releaseStoreFile.isNullOrBlank() &&
    file(releaseStoreFile).isFile &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

  signingConfigs {
    if (hasReleaseSigning) {
      create("release") {
        storeFile = file(releaseStoreFile!!)
        storePassword = releaseStorePassword
        keyAlias = releaseKeyAlias
        keyPassword = releaseKeyPassword
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      if (hasReleaseSigning) {
        signingConfig = signingConfigs.getByName("release")
      }
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    jniLibs {
      useLegacyPackaging = false
    }
  }
}

kotlin {
  jvmToolchain(17)
}

chaquopy {
  defaultConfig {
    version = "3.11"
    val localProperties = Properties().apply {
      val propsFile = rootProject.file("local.properties")
      if (propsFile.isFile) {
        propsFile.inputStream().use(::load)
      }
    }
    val configuredBuildPython = localProperties.getProperty("buildPython")
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?: System.getenv("BUILD_PYTHON")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
      ?: listOf(
        "C:/Users/naska/AppData/Local/Programs/Python/Python311/python.exe",
        "C:/Users/naska/AppData/Roaming/uv/python/cpython-3.11-windows-x86_64-none/python.exe"
      ).firstOrNull { file(it).isFile }
    if (configuredBuildPython != null) {
      buildPython(configuredBuildPython)
    }
    pip {
      install("yt-dlp==2026.11.23")
    }
  }
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)

  // DataStore Preferences & Storage
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.documentfile)

  // OkHttp & Serialization
  implementation(libs.okhttp)
  implementation(libs.kotlinx.serialization.json)

  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
}
