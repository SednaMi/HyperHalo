import java.io.File
import java.util.Properties

plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

val sdkDirPath: String? = run {
    val localPropsFile = rootProject.file("local.properties")
    val fromProps = if (localPropsFile.exists()) {
        Properties().apply {
            localPropsFile.inputStream().use { load(it) }
        }.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }
    } else {
        null
    }
    fromProps
        ?: System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
        ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }
}

val androidJar: File = run {
    val sdkDir = sdkDirPath?.let { file(it) }
        ?: error("Unable to locate Android SDK directory for :hidden-api-stub")
    val platformsDir = File(sdkDir, "platforms")
    val candidates = platformsDir.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("android-") }
        ?.sortedByDescending { it.name.removePrefix("android-").toDoubleOrNull() ?: 0.0 }
        .orEmpty()
    candidates.map { File(it, "android.jar") }
        .firstOrNull { it.exists() }
        ?: error("Unable to locate android.jar inside ${platformsDir.absolutePath}")
}

dependencies {
    compileOnly(files(androidJar))
}
