import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) {
        f.inputStream().use { load(it) }
    }
}

fun signingProp(key: String): String? =
    localProps.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: System.getenv(key)?.takeIf { it.isNotBlank() }

android {
    namespace = "com.hyperhalo"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.sednami.hyperhalo"
        minSdk = 31
        targetSdk = 36
        versionCode = 10
        versionName = "0.7.0"
    }

    signingConfigs {
        val storePath = signingProp("RELEASE_STORE_FILE")
        val storeFileObj = storePath?.let { rootProject.file(it) }?.takeIf { it.exists() }
        val storePwd = signingProp("RELEASE_STORE_PASSWORD")
        val keyAliasVal = signingProp("RELEASE_KEY_ALIAS")
        val keyPwd = signingProp("RELEASE_KEY_PASSWORD")
        if (storeFileObj != null && storePwd != null && keyAliasVal != null && keyPwd != null) {
            create("release") {
                storeFile = storeFileObj
                storePassword = storePwd
                keyAlias = keyAliasVal
                keyPassword = keyPwd
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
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
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.dynamicanimation)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)

    // Miuix — HyperOS native Compose UI
    implementation(libs.miuix.ui)
    implementation(libs.miuix.preference)

    // libxposed Modern Xposed API 102
    compileOnly(libs.libxposed.api)
    compileOnly(project(":hidden-api-stub"))
    implementation(libs.libxposed.service)

    // Network & JSON
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // Offline QR decoding for the hover capsule (image -> WeChat / Alipay / browser)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
}
