plugins {
    id("com.android.application")   // AGP 9: Kotlin support is built in
}

kotlin {
    jvmToolchain(21)
}

val run = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "com.ab0x.sunnahradio"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ab0x.sunnahradio"
        minSdk = 26
        targetSdk = 36
        versionCode = run
        versionName = "1.0.$run"
    }

    signingConfigs {
        create("release") {
            // Committed key so every build can update the installed app. Override with env vars if desired.
            storeFile = file(System.getenv("KS_FILE") ?: "sunnahradio.jks")
            storePassword = System.getenv("KS_PASS") ?: "sunnahradio"
            keyAlias = System.getenv("KS_ALIAS") ?: "sunnahradio"
            keyPassword = System.getenv("KS_PASS") ?: "sunnahradio"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
}
