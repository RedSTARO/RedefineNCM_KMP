import com.android.build.api.variant.FilterConfiguration.FilterType.ABI
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

val appVersionCode = rootProject.extra["redefineNcmVersionCode"] as Int
val appVersionName = rootProject.extra["redefineNcmVersionName"] as String

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}
dependencies {
    implementation(projects.shared)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)

    implementation(libs.androidx.activity.compose)
    implementation(libs.koin.android)

    // Media3 needed directly: PlaybackService extends MediaSessionService and uses MediaSession.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)

    implementation(libs.compose.uiToolingPreview)
    debugImplementation(libs.compose.uiTooling)

    // Coil: needed in androidApp to implement SingletonImageLoader.Factory
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)
}

android {
    namespace = "com.leejlredstar.redefinencm.kmp"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.leejlredstar.redefinencm.kmp"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = appVersionCode
        versionName = appVersionName
    }
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            // Variant outputs below keep only this universal APK for debug, and only
            // the per-ABI APKs for release. R8 runs once for all release outputs.
            isUniversalApk = true
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            // Distinct applicationId so a debug build installs beside an installed release
            // instead of replacing it. The two are signed with different keys, so an in-place
            // update is impossible anyway; without this the only path is uninstalling the
            // release, which destroys its data.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val isAbiSplit = output.filters.any { it.filterType == ABI }
            output.enabled.set(if (variant.buildType == "release") isAbiSplit else !isAbiSplit)
        }
    }
}
