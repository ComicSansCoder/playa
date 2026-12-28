import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// Your own interface font, for a build that stays with you: -Pplaya.fonts=<folder> (see README).
val ownFonts = providers.gradleProperty("playa.fonts").orNull?.let { file(it) }
    ?.also { if (!it.resolve("res/font").isDirectory) throw GradleException("No res/font in $it") }

android {
    namespace = "app.playa"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "app.playa"
        minSdk = 34
        targetSdk = 36
        versionCode = 16
        versionName = "1.6.1"
        // Says so in Settings, and before anyone publishes it by mistake.
        if (ownFonts != null) versionNameSuffix = "-private"
        // Today's phones are arm64. One ABI keeps the libVLC native libraries (and the APK) small.
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes {
        // Release builds are what goes on the phone (Compose is much faster shrunk and optimised).
        // Debug builds are left unsigned here too: signDebug signs them with the release key, so
        // either installs over the other.
        debug { signingConfig = null }
        release {
            // R8 shrinks the code; proguard-rules.pro keeps what is reached by reflection or JNI.
            // Left unsigned here: signRelease (below) signs it with the release key.
            // No pointer to a commit inside the APK.
            vcsInfo.include = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    sourceSets.named("main") {
        val faces = if (ownFonts == null) "openFonts" else "ownFonts"
        kotlin.directories += "src/$faces/java"
        res.directories += ownFonts?.resolve("res")?.path ?: "src/openFonts/res"
    }
    buildFeatures { compose = true; buildConfig = true }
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.11.0")
    // Android ships org.json; the JVM unit tests need their own copy.
    testImplementation("org.json:json:20250517")

    testImplementation("junit:junit:4.13.2")
}

/*
 * Signing, outside AGP because AGP can't sign with a key-rotation lineage. Debug and release
 * builds are both signed with the release key.
 * Playa used to be signed with the debug key; the lineage says the release key replaces it, so
 * the new APK installs as an update (data and folder access kept), and an APK signed only with
 * the debug key can no longer replace it. The key, its password and the lineage live outside the
 * repo, in the folder named by keystore.properties (default ~/android-dev/playa-signing).
 */
val signingProps = file(providers.gradleProperty("playa.signing").getOrElse("${System.getProperty("user.home")}/android-dev/playa-signing/keystore.properties"))

fun buildTool(name: String) = androidComponents.sdkComponents.sdkDirectory.get().asFile.resolve("build-tools").listFiles()!!
    .filter { it.resolve("apksigner").exists() }.maxBy { it.name }.resolve(name).path

/** align<Variant> and sign<Variant>: app-<variant>-unsigned.apk -> app-<variant>.apk. */
fun signing(variant: String): TaskProvider<Exec> {
    val cap = variant.replaceFirstChar { it.uppercase() }
    val dir = layout.buildDirectory.dir("outputs/apk/$variant")
    val unsigned = dir.map { it.file("app-$variant-unsigned.apk") }
    val aligned = dir.map { it.file("app-$variant-aligned.apk") }
    val signed = dir.map { it.file("app-$variant.apk") }
    val align = tasks.register<Exec>("align$cap") {
        inputs.file(unsigned); outputs.file(aligned)
        doFirst { commandLine(buildTool("zipalign"), "-P", "16", "-f", "4", unsigned.get().asFile.path, aligned.get().asFile.path) }
    }
    return tasks.register<Exec>("sign$cap") {
        description = "Signs the $variant APK with the release key and its rotation lineage."
        dependsOn(align)
        inputs.file(aligned); outputs.file(signed)
        doFirst {
            if (!signingProps.exists()) throw GradleException("No signing setup at $signingProps (see README, Signing)")
            val p = Properties().apply { signingProps.inputStream().use { load(it) } }
            commandLine(buildTool("apksigner"), "sign",
                "--ks", p.getProperty("oldStoreFile"), "--ks-key-alias", "androiddebugkey", "--ks-pass", "pass:android",
                "--next-signer", "--ks", p.getProperty("storeFile"), "--ks-key-alias", p.getProperty("keyAlias"), "--ks-pass", "file:" + p.getProperty("passwordFile"),
                "--lineage", p.getProperty("lineage"),
                "--out", signed.get().asFile.path, aligned.get().asFile.path)
        }
        doLast { aligned.get().asFile.delete() }
    }
}
val signDebug = signing("debug")
val signRelease = signing("release")
afterEvaluate {
    tasks.named("alignDebug") { dependsOn("packageDebug") }
    tasks.named("alignRelease") { dependsOn("packageRelease") }
    tasks.named("assembleDebug") { finalizedBy(signDebug) }
    tasks.named("assembleRelease") { finalizedBy(signRelease) }
}
