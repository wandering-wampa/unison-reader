import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The default build reads and listens from a UnisonServer: the server does the sentence sync, so the speech
// model (21 MB) and ONNX Runtime (about 75 MB for the two ABIs) stay out of the APK, and importing files is
// off. `-Pstandalone` builds the app that also imports books and syncs them on the device, as it did up to
// 0.9: gradlew :app:assembleDebug -Pstandalone
// Opt in only for the privately paired, same-package Reader upgrade.
val tvVersionCode = 30
val tvVersionName = "0.18.8-tv"
require(!providers.gradleProperty("household").isPresent) {
    "Use -PphoneHousehold (not -Phousehold) to build the paired household phone APK."
}
val fireTv = providers.gradleProperty("fireTv").isPresent
val phoneHousehold = fireTv || providers.gradleProperty("phoneHousehold").isPresent
val standalone = providers.gradleProperty("standalone").isPresent

// A server address of your own stays out of the repository: local.properties may carry
// `unison.defaultServer=host.name`, which the sign-in form then starts with. Without it the form starts empty.
// `-PpublicBuild` ignores it, for an APK that is handed to other people: gradlew :app:assembleDebug -PpublicBuild
val publicBuild = providers.gradleProperty("publicBuild").isPresent
val household = Properties().apply {
    val file = project.file("household-local/build.properties")
    if (phoneHousehold) {
        require(file.isFile) {
            "Household build requires app/household-local/build.properties (missing at ${file.path})."
        }
        file.inputStream().use { load(it) }
    }
}
fun householdValue(key: String) = household.getProperty(key, "").also {
    require(it.matches(Regex("[A-Za-z0-9.:/_-]*")))
}
val defaultServer = if (phoneHousehold) householdValue("server") else if (publicBuild) "" else rootProject.file("local.properties").takeIf { it.exists() }?.let { f -> Properties().apply { f.inputStream().use { load(it) } }.getProperty("unison.defaultServer") }.orEmpty().trim()
require(Regex("[A-Za-z0-9.:/_-]*").matches(defaultServer)) { "unison.defaultServer in local.properties is not a host name or address" }

// Some TV launchers look up legacy raster mipmaps directly. Keep the phone
// artwork out of those slots without maintaining another set of bitmaps.
val tvIcons = tasks.register<Copy>("prepareTvIcons") {
    into(layout.buildDirectory.dir("generated/tvIcons"))
    for (density in listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")) {
        for (icon in listOf("ic_unison", "ic_unison_round")) {
            from("src/fireTv/res/drawable-nodpi/unison_wide_launcher.png") {
                into("mipmap-$density")
                rename { "$icon.png" }
            }
        }
    }
}

android {
    namespace = "dev.homescreenreader"
    if (phoneHousehold) {
        require(!standalone)
        for (variant in listOf("debug", "release")) {
            sourceSets[variant].res.srcDir("household-local/res")
            sourceSets[variant].manifest.srcFile(if (fireTv) "src/fireTv/AndroidManifest.xml" else "src/household/AndroidManifest.xml")
            if (fireTv) {
                sourceSets[variant].res.srcDir("src/fireTv/res")
                sourceSets[variant].res.srcDir(layout.buildDirectory.dir("generated/tvIcons"))
            }
        }
    }
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.homescreenreader"
        minSdk = if (fireTv) 30 else 35
        targetSdk = 36
        // Release scripts read the default phone version literals.
        versionCode = 23
        versionName = "0.19.0"
        if (fireTv) {
            versionCode = tvVersionCode
            versionName = tvVersionName
        }
        testInstrumentationRunner = "dev.homescreenreader.ReaderInstrumentation"
        ndk { abiFilters += if (fireTv) listOf("armeabi-v7a", "arm64-v8a", "x86_64") else listOf("arm64-v8a", "x86_64") }
        externalNativeBuild { cmake { targets += "reader"; arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON") } }
        buildConfigField("boolean", "TV_BUILD", fireTv.toString())
        for (key in listOf("TV_GATEWAY", "PHONE_GATEWAY", "FIXTURE_GATEWAY", "QA_USER")) {
            buildConfigField("String", key, "\"${householdValue(key)}\"")
        }
        buildConfigField("boolean", "HOUSEHOLD_LINK", phoneHousehold.toString())
        buildConfigField("boolean", "STANDALONE", standalone.toString())
        buildConfigField("String", "DEFAULT_SERVER", "\"$defaultServer\"")
    }
    buildFeatures { buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    ndkVersion = "27.2.12479018"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    androidResources {
        noCompress += listOf("onnx")
        // The speech model rides along only in the standalone build.
        if (!standalone) ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:!*.onnx"
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/readerAssets"))
}

val prepareReaderAssets by tasks.registering(Copy::class) {
    from(rootProject.file("vendor/foliate-js")) { include("*.js", "LICENSE", "vendor/zip.js", "vendor/fflate.js") }
    into(layout.buildDirectory.dir("generated/readerAssets/foliate"))
}
tasks.named("preBuild").configure {
    dependsOn(prepareReaderAssets)
    if (fireTv) dependsOn(tvIcons)
}

dependencies {
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.viewpager:viewpager:1.0.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    implementation(project(":core"))
    implementation("androidx.documentfile:documentfile:1.1.0")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.json:json:20250517")
    // The code that syncs on the device is compiled either way and only ever runs in the standalone build.
    if (standalone) implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
    else { compileOnly("com.microsoft.onnxruntime:onnxruntime-android:1.31.1"); androidTestCompileOnly("com.microsoft.onnxruntime:onnxruntime-android:1.31.1") }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}
