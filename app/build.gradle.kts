plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// CI builds lace-host with the same LACE_VERSION. The app only accepts a host
// binary that carries its own version.
val laceVersion = providers.environmentVariable("LACE_VERSION").orNull ?: "dev"
val buildNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull() ?: 1
val keystorePath = providers.environmentVariable("LACE_CODE_KEYSTORE").orNull
val keystorePassword = providers.environmentVariable("LACE_CODE_KEYSTORE_PASSWORD").orNull

android {
    namespace = "io.github.theaeltra.lacecode"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "io.github.theaeltra.lacecode"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = laceVersion
    }

    signingConfigs {
        if (keystorePath != null && keystorePassword != null) {
            create("release") {
                storeFile = file(keystorePath)
                storeType = "pkcs12"
                storePassword = keystorePassword
                keyAlias = "lace-code"
                keyPassword = keystorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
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
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Android's own org.json is only a stub in local tests.
    testImplementation(libs.json)
}

abstract class CheckNativeFiles : DefaultTask() {
    @get:Internal
    abstract val files: ConfigurableFileCollection

    @TaskAction
    fun check() {
        val missing = files.filterNot { it.isFile }
        if (missing.isNotEmpty()) {
            throw GradleException("Build the Rust parts first. Missing: ${missing.joinToString()}")
        }
    }
}

val checkNativeFiles = tasks.register<CheckNativeFiles>("checkNativeFiles") {
    files.from(
        layout.projectDirectory.file("src/main/assets/host/lace-host"),
        layout.projectDirectory.file("src/main/assets/host/lace-host-x86_64"),
        layout.projectDirectory.file("src/main/assets/host/lace-host-aarch64"),
        layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/liblace_jni.so"),
    )
}

tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(checkNativeFiles) }
