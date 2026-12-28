import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// pocketcluster-host: a computer (Linux, x86_64) runs llama-server as the coordinator and every
// USB-connected phone lends its RAM as a PocketCluster worker. See host/README.md.
plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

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
val hostVersion = if (onTag) latestTag else "$latestTag-dev"
version = hostVersion // names the distZip pocketcluster-host-<version>.zip

// The planner and the GGUF reader are the app's own files, compiled here unchanged, so the host
// plans exactly like a phone coordinator would (and their unit tests cover both).
val sharedCore = tasks.register<Sync>("sharedCore") {
    from(rootProject.file("app/src/main/java/com/rokapps/pocketcluster/core")) {
        include("Planner.kt", "Gguf.kt")
    }
    into(layout.buildDirectory.dir("generated/shared"))
}

// Version + the llama.cpp tag the phones run (RPC protocol must match).
val buildInfo = tasks.register("buildInfo") {
    val outDir = layout.buildDirectory.dir("generated/buildinfo").get().asFile
    val tagFile = rootProject.file("llama.cpp.version")
    val version = hostVersion
    inputs.file(tagFile)
    inputs.property("version", version)
    outputs.dir(outDir)
    doLast {
        val f = outDir.resolve("pocketcluster-host.properties")
        f.parentFile.mkdirs()
        f.writeText("version=$version\nllamaTag=${tagFile.readText().trim()}\n")
    }
}

kotlin {
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
    sourceSets.named("main") { kotlin.srcDir(sharedCore) }
}
java { targetCompatibility = JavaVersion.VERSION_17; sourceCompatibility = JavaVersion.VERSION_17 }
sourceSets.named("main") { resources.srcDir(buildInfo) }

dependencies {
    implementation(libs.orgjson)
    testImplementation(libs.junit)
}

application {
    mainClass = "com.rokapps.pocketcluster.host.MainKt"
    applicationName = "pocketcluster-host"
}
