import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.OutputDirectory

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "io.github.alejandro12120.vela"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "36.0.0"
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "io.github.alejandro12120.vela"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // Fakes of the generated native classes, used by both JVM and instrumented tests.
    sourceSets {
        getByName("test").kotlin.directories.add("src/sharedTest/java")
        getByName("androidTest").kotlin.directories.add("src/sharedTest/java")
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

abstract class RustJniLibsTask : Exec() {
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty
}

abstract class UniffiBindingsTask : Exec() {
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty
}

val rustInputs = rootProject.fileTree(rootDir) {
    include("Cargo.toml", "Cargo.lock", "rust-toolchain.toml")
    include("vela-android-core/Cargo.toml", "vela-android-core/src/**")
    include("uniffi-bindgen/Cargo.toml", "uniffi-bindgen/src/**")
}

val buildRustJniLibs = tasks.register<RustJniLibsTask>("buildRustJniLibs") {
    workingDir(rootDir)
    inputs.files(rustInputs).withPropertyName("rustSources")
    inputs.property("ndkVersion", android.ndkVersion)
    outputDirectory.set(layout.buildDirectory.dir("rustJniLibs"))
    commandLine(
        "cargo", "ndk", "-t", "arm64-v8a", "-t", "x86_64", "--platform", "33",
        "-o", outputDirectory.get().asFile.absolutePath,
        "build", "--locked", "-p", "vela-android-core",
    )
}

val generateUniffiBindings = tasks.register<UniffiBindingsTask>("generateUniffiBindings") {
    workingDir(rootDir)
    val library = buildRustJniLibs.flatMap {
        it.outputDirectory.file("arm64-v8a/libvela_android_core.so")
    }
    val config = rootProject.layout.projectDirectory.file("vela-android-core/uniffi.toml")
    inputs.files(rustInputs).withPropertyName("rustSources")
    inputs.file(library).withPropertyName("nativeLibrary")
    inputs.file(config).withPropertyName("bindingsConfig")
    outputDirectory.set(layout.buildDirectory.dir("generated/uniffi"))
    commandLine(
        "cargo", "run", "--locked", "-p", "uniffi-bindgen", "--", "generate",
        "--library", library.get().asFile.absolutePath,
        "--language", "kotlin",
        "--out-dir", outputDirectory.get().asFile.absolutePath,
        "--no-format",
    )
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs!!.addGeneratedSourceDirectory(
        buildRustJniLibs, RustJniLibsTask::outputDirectory,
    )
    variant.sources.kotlin!!.addGeneratedSourceDirectory(
        generateUniffiBindings, UniffiBindingsTask::outputDirectory,
    )
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.runtime)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.coroutines.android)
    implementation(libs.lifecycle.viewmodel)
    implementation("${libs.jna.get()}@aar")

    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.bouncycastle)
}
