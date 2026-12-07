plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "app.playa"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "app.playa"
        minSdk = 34
        targetSdk = 36
        versionCode = 5
        versionName = "0.8"
        // Today's phones are arm64. One ABI keeps the libVLC native libraries (and the APK) small.
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes {
        release {
            // R8 shrinks the code; proguard-rules.pro keeps what is reached by reflection or JNI.
            // Signed with the local debug key so it installs without a separate keystore.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures { compose = true }
    testOptions { unitTests.isReturnDefaultValues = true; unitTests.all { it.systemProperty("playa.online", System.getProperty("playa.online") ?: "false"); it.testLogging { showStandardStreams = true } } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    packaging {
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST")
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    // NewPipeExtractor uses java.nio APIs, so it needs the nio flavour of desugaring.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    implementation("org.videolan.android:libvlc-all:3.7.8")
    implementation("net.jthink:jaudiotagger:3.0.1")
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")

    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-common:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")

    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.datastore:datastore-preferences:1.2.1")

    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("io.coil-kt.coil3:coil-compose:3.6.3")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.6.3")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Android ships org.json; the JVM unit tests need their own copy.
    testImplementation("org.json:json:20250517")

    testImplementation("junit:junit:4.13.2")
}
