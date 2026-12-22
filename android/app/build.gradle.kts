plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

android {
    namespace = "dev.welles.moviestick"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.welles.moviestick"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        // Set by CI for every commit on main: versionCode = commits that changed android/, versionName = the last of them.
        versionCode = providers.gradleProperty("moviestick.versionCode").orElse("1").get().toInt()
        versionName = providers.gradleProperty("moviestick.versionName").orElse("dev").get()
        // The server in the home network (spec 6.1); changeable in the app's settings.
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"http://10.0.5.5:50230\"")
    }

    // Release signing from environment (CI secrets).
    val keystoreFile = providers.environmentVariable("MOVIE_STICK_KEYSTORE_FILE").orNull
    signingConfigs {
        if (keystoreFile != null) create("release") {
            storeFile = file(keystoreFile)
            storePassword = providers.environmentVariable("MOVIE_STICK_KEYSTORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("MOVIE_STICK_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("MOVIE_STICK_KEY_PASSWORD").get()
        }
    }

    buildTypes {
        release {
            if (keystoreFile != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.material3.navigation.suite)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.androidx.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(libs.room.runtime)
    implementation(libs.sqlite.bundled)
    ksp(libs.room.compiler)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.tink.android)
    implementation(libs.work.runtime)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
}

room {
    // Exported and committed: the basis for migrations of the local index and progress.
    schemaDirectory("$projectDir/schemas")
}

// Release APK: movie-stick-<version>.apk
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { output ->
            (output as? com.android.build.api.variant.impl.VariantOutputImpl)?.outputFileName?.set("movie-stick-${output.versionName.get()}.apk")
        }
    }
}
