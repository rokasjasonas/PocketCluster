import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

// Version comes from the latest git tag (vMAJOR.MINOR.PATCH); "-dev" when HEAD is not on it.
fun git(vararg args: String): String? {
    val result = providers.exec {
        commandLine("git", *args)
        workingDir = rootDir
        isIgnoreExitValue = true
    }
    return if (result.result.get().exitValue == 0) result.standardOutput.asText.get().trim() else null
}
val latestTag = git("describe", "--tags", "--abbrev=0")?.removePrefix("v") ?: "0.0.0"
val onTag = git("describe", "--tags", "--exact-match") != null
val semver = (latestTag.split(".").map { it.toIntOrNull() ?: 0 } + listOf(0, 0, 0)).take(3)
val appVersionName = if (onTag) latestTag else "$latestTag-dev"
val appVersionCode = (semver[0] * 10000 + semver[1] * 100 + semver[2]).coerceAtLeast(1)

// llama-server / ggml-rpc-server and their libraries, cross-compiled into src/main/jniLibs.
// Re-runs only when the pinned llama.cpp tag or the script changes.
val buildLlama by tasks.registering(Exec::class) {
    val root = rootProject.layout.projectDirectory
    inputs.file(root.file("llama.cpp.version"))
    inputs.file(root.file("scripts/build-llama.sh"))
    outputs.dir(layout.projectDirectory.dir("src/main/jniLibs"))
    outputs.cacheIf { false }
    workingDir = root.asFile
    commandLine("bash", "scripts/build-llama.sh")
}
tasks.named("preBuild") { dependsOn(buildLlama) }

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    // Shizuku: shell-level "am kill-all" on Android 14+, where apps may no longer close other apps.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    testImplementation(libs.junit)
    testImplementation(libs.orgjson) // real org.json; the android.jar one is a stub in unit tests
}

android {
    namespace = "com.rokapps.pocketcluster"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.rokapps.pocketcluster"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = appVersionCode
        versionName = appVersionName
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    packaging {
        // The executables ship as lib*.so and must exist as real files in nativeLibraryDir
        // to be exec()-able, so native libraries are extracted at install time.
        jniLibs { useLegacyPackaging = true }
    }
    buildFeatures { compose = true }
    buildTypes {
        getByName("release") { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
