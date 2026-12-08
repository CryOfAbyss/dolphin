import java.util.Base64
import java.util.zip.ZipInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.androidx.baselineprofile)
}

// CryOfAbyssTEAM: stable test signing for the debug builds.
// The CI workflow builds on a fresh machine every run, so AGP's default
// debug keystore (~/.android/debug.keystore) is regenerated every time and
// every APK comes out with a different signature — Android then refuses to
// install it over the previous build, forcing a full uninstall (which wipes
// the All Files Access grant and all app-internal preferences).
// To keep one stable signature, a dedicated PUBLIC test key ships in the
// repo as base64 text (test_signing/keystore.b64, the same text-only trick
// as the overlay art packs) and is decoded here at configuration time.
// This key is throwaway and world-readable BY DESIGN: it only signs test
// builds. NEVER use it for a release build — the real release key is kept
// in secrets and gets wired in at the release stage.
val cryofabyssTestKeystore: File = layout.buildDirectory
    .file("testSigning/cryofabyss-test.p12").get().asFile
run {
    val encodedKeystore = file("test_signing/keystore.b64").readText()
        .replace(Regex("\\s"), "")
    cryofabyssTestKeystore.parentFile.mkdirs()
    cryofabyssTestKeystore.writeBytes(Base64.getDecoder().decode(encodedKeystore))
}

@Suppress("UnstableApiUsage")
android {
    compileSdk = 37
    ndkVersion = "30.0.15729638"

    buildFeatures {
        compose = true
        viewBinding = true
        buildConfig = true
        resValues = true
    }

    compileOptions {
        // Flag to enable support for the new language APIs
        isCoreLibraryDesugaringEnabled = true

        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // This is important as it will run lint but not abort on error
        // Lint has some overly obnoxious "errors" that should really be warnings
        abortOnError = false

        //Uncomment disable lines for test builds...
        //disable "MissingTranslation"
        //disable "ExtraTranslation"
    }

    defaultConfig {
        applicationId = "org.dolphinemu.dolphinemu"
        minSdk = 24
        targetSdk = 37

        versionCode = getBuildVersionCode()

        versionName = getGitVersion()

        buildConfigField("String", "GIT_HASH", "\"${getGitHash()}\"")
        buildConfigField("String", "BRANCH", "\"${getBranch()}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // CryOfAbyssTEAM: PUBLIC test key (decoded from
        // test_signing/keystore.b64 above). The passwords live here on
        // purpose: the key is a throwaway whose only job is giving every
        // CI test build the same signature. It must never sign a release.
        create("cryofabyssTest") {
            storeFile = cryofabyssTestKeystore
            storePassword = "cryofabyss-test"
            keyAlias = "cryofabyss-test"
            keyPassword = "cryofabyss-test"
        }

        create("release") {
            if (project.hasProperty("keystore")) {
                storeFile = file(project.property("keystore")!!)
                storePassword = project.property("storepass").toString()
                keyAlias = project.property("keyalias").toString()
                keyPassword = project.property("keypass").toString()
            }
        }
    }

    // Define build types, which are orthogonal to product flavors.
    buildTypes {
        // Signed by release key, allowing for upload to Play Store.
        release {
            if (project.hasProperty("keystore")) {
                signingConfig = signingConfigs.getByName("release")
            }

            resValue("string", "app_name_suffixed", "Dolphin Emulator")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }

        // Signed by debug key disallowing distribution on Play Store.
        // Attaches "debug" suffix to the package name, allowing installation alongside the release build.
        debug {
            // CryOfAbyssTEAM: sign test builds with the shared test key so
            // every CI build can install over the previous one. Without
            // this, AGP falls back to the machine-local debug keystore,
            // which is regenerated on every fresh CI runner.
            signingConfig = signingConfigs.getByName("cryofabyssTest")

            // CryOfAbyssTEAM: keep the installed app name clean (no "Debug").
            resValue("string", "app_name_suffixed", "Dolphin Emulator")
            applicationIdSuffix = ".debug"
            // CryOfAbyssTEAM: no "-debug" version suffix — the user-facing
            // version string is the clean git version (e.g. "58885a3", not
            // "58885a3-debug"). The package suffix above is KEPT on purpose:
            // it is part of the installed app's identity
            // (org.dolphinemu.dolphinemu.debug), so dropping it would make
            // every new build a separate app instead of an update-install
            // over the previous build. Signing (cryofabyssTest), the
            // versionCode scheme and the APK file name are likewise
            // unchanged, and this variant is already non-debuggable (see
            // isDebuggable below) — the displayed version name is the only
            // thing that changes.
            // CryOfAbyssTEAM (perf): capture the one release-build advantage
            // that costs the debug scheme nothing — with debuggable off, ART
            // drops its extra JNI instrumentation (CheckJNI) on the app's
            // frequent JNI calls. The native core is unaffected (it is built
            // RelWithDebInfo/-O2 for every variant via defaultConfig below).
            // Package suffix, app name and test signing above are
            // deliberately unchanged; fork diagnostics are log-based and
            // never attach a debugger, so nothing in the workflow needs this.
            isDebuggable = false
            isJniDebuggable = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../../../CMakeLists.txt")
            version = "3.25.0+"
        }
    }
    namespace = "org.dolphinemu.dolphinemu"

    defaultConfig {
        ndk {
            // We only officially support arm64-v8a and x86_64.
            // If you want to try building other ABIs anyway, you need -DENABLE_GENERIC=ON.
            abiFilters += listOf("arm64-v8a", "x86_64") //, "armeabi-v7a", "x86"
        }

        externalNativeBuild {
            cmake {
                arguments(
                    "-DANDROID_STL=c++_static",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DCMAKE_BUILD_TYPE=RelWithDebInfo"
                    // , "-DENABLE_GENERIC=ON"
                )

                // Uncomment the line below if you don't want to build the C++ unit tests
                //targets("main", "hook_impl", "main_hook", "gsl_alloc_hook", "file_redirect_hook")
            }
        }
    }

    packaging {
        jniLibs.useLegacyPackaging = true
    }

    sourceSets {
        getByName("main") {
            // CryOfAbyssTEAM: the Sys directory staged by the stageSysAssets
            // task below (build/generated/sysAssets/Sys) becomes part of the
            // APK assets, in the "Sys/..." layout that
            // DirectoryInitialization.extractSysDirectory() expects.
            assets.srcDir("build/generated/sysAssets")
            // CryOfAbyssTEAM: the XMB Background recording staged by the
            // stageXmbWavesAsset task below (build/generated/xmbRes/raw)
            // becomes R.raw.xmb_waves_navy.
            res.srcDir("build/generated/xmbRes")
        }
    }
}

// CryOfAbyssTEAM: brand the debug APK file name. The workflow uploads
// build/outputs/apk/debug/*.apk, so this fixed name is picked up as-is.
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach { output ->
            (output as com.android.build.api.variant.impl.VariantOutputImpl)
                .outputFileName.set("Dolphin-CryOfAbyssTEAM.apk")
        }
    }
}

dependencies {
    baselineProfile(project(":benchmark"))
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.slidingpanelayout)
    implementation(libs.material)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.profileinstaller)

    // Kotlin extensions for lifecycle components
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // Android TV UI libraries.
    implementation(libs.androidx.leanback)
    implementation(libs.androidx.tvprovider)
    implementation(libs.androidx.swiperefreshlayout)

    // For loading game covers from disk and GameTDB
    implementation(libs.coil)
    implementation(libs.coil.compose)
    // CryOfAbyssTEAM: animated GIF/WebP decoding for the XMB home
    // Background picture (Coil's stock setup only decodes statics).
    implementation(libs.coil.gif)

    // For loading custom GPU drivers
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.filepicker)

    // Jetpack Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.runtime.livedata)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.compose.ui.tooling.preview)

    implementation(libs.accompanist)
}

fun getGitVersion(): String {
    try {
        return ProcessBuilder("git", "describe", "--always", "--long")
            .directory(project.rootDir)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start().inputStream.bufferedReader().use { it.readText() }
            .trim()
            .replace(Regex("(-0)?-[^-]+$"), "")
    } catch (e: Exception) {
        logger.error("Cannot find git, defaulting to dummy version number")
    }

    return "0.0"
}

fun getBuildVersionCode(): Int {
    var isReleaseBuild = false
    val gitVersionCode = try {
        val commitCount = Integer.valueOf(
            ProcessBuilder("git", "rev-list", "--first-parent", "--count", "HEAD")
                .directory(project.rootDir)
                .redirectOutput(ProcessBuilder.Redirect.PIPE)
                .redirectError(ProcessBuilder.Redirect.PIPE)
                .start().inputStream.bufferedReader().use { it.readText() }
                .trim()
        )

        isReleaseBuild = ProcessBuilder("git", "describe", "--exact-match", "HEAD")
            .directory(project.rootDir)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start()
            .waitFor() == 0

        commitCount * 2 + (if (isReleaseBuild) 0 else 1)
    } catch (e: Exception) {
        logger.error("Cannot find git, defaulting to dummy version code")
        1
    }

    // CryOfAbyssTEAM: the CI workflow checks out with the default shallow
    // fetch depth, so the git commit count above collapses to a constant
    // there and the version code would never increase — and any build ever
    // produced from a full checkout would make every later CI build look
    // like a downgrade, which Android refuses to install. GitHub Actions
    // sets GITHUB_RUN_NUMBER on every run and it grows monotonically for
    // this workflow, so when it is present, derive the code from it
    // instead. The 1000 offset keeps CI codes above every code the git
    // formula produced during the shallow-checkout era. Outside CI the
    // original git-based value is used unchanged.
    val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
    if (ciRunNumber != null) {
        val ciVersionCode = 1000 + ciRunNumber * 2 + (if (isReleaseBuild) 0 else 1)
        return maxOf(gitVersionCode, ciVersionCode)
    }

    return gitVersionCode
}

fun getGitHash(): String {
    try {
        return ProcessBuilder("git", "rev-parse", "HEAD")
            .directory(project.rootDir)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start().inputStream.bufferedReader().use { it.readText() }
            .trim()
    } catch (e: Exception) {
        logger.error("Cannot find git, defaulting to dummy git hash")
    }

    return "0"
}

fun getBranch(): String {
    try {
        return ProcessBuilder("git", "rev-parse", "--abbrev-ref", "HEAD")
            .directory(project.rootDir)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start().inputStream.bufferedReader().use { it.readText() }
            .trim()
    } catch (e: Exception) {
        logger.error("Cannot find git, defaulting to dummy git hash")
    }

    return "master"
}

// CryOfAbyssTEAM: custom GameCube touch-overlay button art.
// The PNG art ships as a base64 pack (gc_ui/pack.b64, a base64-wrapped ZIP)
// so it can be maintained as text. This task unpacks the pack over the stock
// drawable resources before resources are processed, replacing the default
// and pressed images of the GameCube A/B/X/Y/Z/L/R/Start buttons in every
// density bucket. The D-Pad, stick, Select and Settings images in the pack
// do not match the structure of the stock resources and are not installed.
// The pack also carries BUTTON_UI.png (the PPSSPP layout-switch disc), which
// is installed as the new button_ui drawable used by the Dual Layout toggle,
// and BUTTON_SETTINGS.png (the gear), installed as the shared button_settings
// drawable used by the overlay's emulation-menu button on every controller
// family (this pack is its single writer; the Wii and Classic packs carry a
// byte-identical gear that is deliberately not installed).
val gcOverlayArtTargets = mapOf(
    "BUTTON_A.png" to listOf("gcpad_a.png", "gcpad_a_pressed.png"),
    "BUTTON_B.png" to listOf("gcpad_b.png", "gcpad_b_pressed.png"),
    "BUTTON_X.png" to listOf("gcpad_x.png", "gcpad_x_pressed.png"),
    "BUTTON_Y.png" to listOf("gcpad_y.png", "gcpad_y_pressed.png"),
    "BUTTON_Z.png" to listOf("gcpad_z.png", "gcpad_z_pressed.png"),
    "BUTTON_L.png" to listOf("gcpad_l.png", "gcpad_l_pressed.png"),
    "BUTTON_R.png" to listOf("gcpad_r.png", "gcpad_r_pressed.png"),
    "BUTTON_START.png" to listOf("gcpad_start.png", "gcpad_start_pressed.png"),
    "BUTTON_UI.png" to listOf("button_ui.png"),
    "BUTTON_SETTINGS.png" to listOf("button_settings.png")
)
val gcOverlayArtDensities =
    listOf("drawable-hdpi", "drawable-xhdpi", "drawable-xxhdpi", "drawable-xxxhdpi")

val unpackGcUiAssets by tasks.registering {
    val packFile = file("gc_ui/pack.b64")
    inputs.file(packFile)
    doLast {
        val zipBytes = Base64.getMimeDecoder().decode(packFile.readText())
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val targets = gcOverlayArtTargets[entry.name]
                if (targets != null) {
                    val pngBytes = zip.readBytes()
                    for (target in targets) {
                        for (density in gcOverlayArtDensities) {
                            val outFile = file("src/main/res/$density/$target")
                            if (outFile.parentFile.isDirectory) {
                                outFile.writeBytes(pngBytes)
                            }
                        }
                    }
                }
                entry = zip.nextEntry
            }
        }
    }
}

// CryOfAbyssTEAM: custom Wii Remote + Nunchuk touch-overlay button art.
// Ships as a base64 pack (wii_ui/pack.b64) like the GameCube art above and
// is unpacked the same way, replacing the default and pressed images of
// the Wii Remote A/B/1/2/+/-/Home and Nunchuk C/Z buttons in every density
// bucket. The pack also carries the revised D-Pad/stick art drawn to the
// structure of the shared stock resources (one whole-cross D-Pad image;
// separate stick ring and knob images), and this pack is the single writer
// of the shared gcwii_dpad*/gcwii_joystick* targets: DPAD_CROSS fills all
// three D-Pad slots (the pressed-direction highlight is not differentiated),
// STICK_RING fills the stick range, and STICK_KNOB fills the stick knob and,
// so the GameCube C-stick matches every other stick, gcpad_c. The set's
// original four separate D-Pad buttons and composite Nunchuk stick image
// do not match that structure and are not installed. Select and Settings
// have no slot in
// the Wii overlays. The wiimote_plus/minus/home resources replaced here
// are shared with the Classic overlay, so this pack also skins the
// Classic +/-/Home buttons (single writer: the Classic pack never writes
// them, even though it carries byte-identical copies).
val wiiOverlayArtTargets = mapOf(
    "BUTTON_A.png" to listOf("wiimote_a.png", "wiimote_a_pressed.png"),
    "BUTTON_B.png" to listOf("wiimote_b.png", "wiimote_b_pressed.png"),
    "BUTTON_1.png" to listOf("wiimote_one.png", "wiimote_one_pressed.png"),
    "BUTTON_2.png" to listOf("wiimote_two.png", "wiimote_two_pressed.png"),
    "BUTTON_PLUS.png" to listOf("wiimote_plus.png", "wiimote_plus_pressed.png"),
    "BUTTON_MINUS.png" to listOf("wiimote_minus.png", "wiimote_minus_pressed.png"),
    "BUTTON_HOME.png" to listOf("wiimote_home.png", "wiimote_home_pressed.png"),
    "BUTTON_C.png" to listOf("nunchuk_c.png", "nunchuk_c_pressed.png"),
    "BUTTON_Z.png" to listOf("nunchuk_z.png", "nunchuk_z_pressed.png"),
    "DPAD_CROSS.png" to listOf(
        "gcwii_dpad.png",
        "gcwii_dpad_pressed_one_direction.png",
        "gcwii_dpad_pressed_two_directions.png"
    ),
    "STICK_RING.png" to listOf("gcwii_joystick_range.png"),
    "STICK_KNOB.png" to listOf(
        "gcwii_joystick.png", "gcwii_joystick_pressed.png",
        "gcpad_c.png", "gcpad_c_pressed.png"
    )
)
val wiiOverlayArtDensities =
    listOf("drawable-hdpi", "drawable-xhdpi", "drawable-xxhdpi", "drawable-xxxhdpi")

val unpackWiiUiAssets by tasks.registering {
    val packFile = file("wii_ui/pack.b64")
    inputs.file(packFile)
    doLast {
        val zipBytes = Base64.getMimeDecoder().decode(packFile.readText())
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val targets = wiiOverlayArtTargets[entry.name]
                if (targets != null) {
                    val pngBytes = zip.readBytes()
                    for (target in targets) {
                        for (density in wiiOverlayArtDensities) {
                            val outFile = file("src/main/res/$density/$target")
                            if (outFile.parentFile.isDirectory) {
                                outFile.writeBytes(pngBytes)
                            }
                        }
                    }
                }
                entry = zip.nextEntry
            }
        }
    }
}

// CryOfAbyssTEAM: custom Classic Controller touch-overlay button art.
// Ships as a base64 pack (classic_ui/pack.b64) and is unpacked the same
// way as the GameCube and Wii packs above, replacing the default and
// pressed images of the Classic A/B/X/Y/L/R/ZL/ZR buttons in every
// density bucket. The pack's PLUS/MINUS/HOME images are deliberately NOT
// written here: they are byte-identical to the Wii pack's copies and are
// installed through the shared wiimote_plus/minus/home resources by the
// Wii pack (single writer per resource; do not "fix" this omission).
// The D-Pad, stick, Select and Settings images are not installed (shared
// whole-cross/stick structure; no overlay slot), same as the other packs.
val classicOverlayArtTargets = mapOf(
    "BUTTON_A.png" to listOf("classic_a.png", "classic_a_pressed.png"),
    "BUTTON_B.png" to listOf("classic_b.png", "classic_b_pressed.png"),
    "BUTTON_X.png" to listOf("classic_x.png", "classic_x_pressed.png"),
    "BUTTON_Y.png" to listOf("classic_y.png", "classic_y_pressed.png"),
    "BUTTON_L.png" to listOf("classic_l.png", "classic_l_pressed.png"),
    "BUTTON_R.png" to listOf("classic_r.png", "classic_r_pressed.png"),
    "BUTTON_ZL.png" to listOf("classic_zl.png", "classic_zl_pressed.png"),
    "BUTTON_ZR.png" to listOf("classic_zr.png", "classic_zr_pressed.png")
)
val classicOverlayArtDensities =
    listOf("drawable-hdpi", "drawable-xhdpi", "drawable-xxhdpi", "drawable-xxxhdpi")

val unpackClassicUiAssets by tasks.registering {
    val packFile = file("classic_ui/pack.b64")
    inputs.file(packFile)
    doLast {
        val zipBytes = Base64.getMimeDecoder().decode(packFile.readText())
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val targets = classicOverlayArtTargets[entry.name]
                if (targets != null) {
                    val pngBytes = zip.readBytes()
                    for (target in targets) {
                        for (density in classicOverlayArtDensities) {
                            val outFile = file("src/main/res/$density/$target")
                            if (outFile.parentFile.isDirectory) {
                                outFile.writeBytes(pngBytes)
                            }
                        }
                    }
                }
                entry = zip.nextEntry
            }
        }
    }
}

// CryOfAbyssTEAM: NFS Underground (GameCube) RACE touch-overlay art.
// Ships as a base64 pack (ug_ui/pack.b64) like the other sets, but unlike
// them it does NOT overwrite any stock resource: the images install as
// new ug_* drawables that InputOverlay only loads while the per-game NFS
// Underground Layout 2 is active — skins for the eight GameCube buttons
// (throttle R, brake/reverse L, nitrous B, e-brake A, shift up Y, shift
// down X, reset car Z, start), the menu gear for that layout, and the
// four discrete steer/camera buttons that exist only in that layout.
// Layout 1 and all other games never see them.
val ugOverlayArtTargets = mapOf(
    "BUTTON_THROTTLE.png" to listOf("ug_throttle.png"),
    "BUTTON_BRAKE_REVERSE.png" to listOf("ug_brake_reverse.png"),
    "BUTTON_NITROUS.png" to listOf("ug_nitrous.png"),
    "BUTTON_E_BRAKE.png" to listOf("ug_e_brake.png"),
    "BUTTON_SHIFT_UP.png" to listOf("ug_shift_up.png"),
    "BUTTON_SHIFT_DOWN.png" to listOf("ug_shift_down.png"),
    "BUTTON_RESET_CAR.png" to listOf("ug_reset_car.png"),
    "BUTTON_START.png" to listOf("ug_start.png"),
    "BUTTON_SETTINGS.png" to listOf("ug_settings.png"),
    "BUTTON_STEER_LEFT.png" to listOf("ug_steer_left.png"),
    "BUTTON_STEER_RIGHT.png" to listOf("ug_steer_right.png"),
    "BUTTON_CHANGE_CAMERA.png" to listOf("ug_change_camera.png"),
    "BUTTON_LOOK_BACK.png" to listOf("ug_look_back.png")
)
val ugOverlayArtDensities =
    listOf("drawable-hdpi", "drawable-xhdpi", "drawable-xxhdpi", "drawable-xxxhdpi")

val unpackUgUiAssets by tasks.registering {
    val packFile = file("ug_ui/pack.b64")
    inputs.file(packFile)
    doLast {
        val zipBytes = Base64.getMimeDecoder().decode(packFile.readText())
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val targets = ugOverlayArtTargets[entry.name]
                if (targets != null) {
                    val pngBytes = zip.readBytes()
                    for (target in targets) {
                        for (density in ugOverlayArtDensities) {
                            val outFile = file("src/main/res/$density/$target")
                            if (outFile.parentFile.isDirectory) {
                                outFile.writeBytes(pngBytes)
                            }
                        }
                    }
                }
                entry = zip.nextEntry
            }
        }
    }
}

// CryOfAbyssTEAM: stage the Sys data directory into the APK assets.
// DirectoryInitialization.extractSysDirectory() copies the asset folder
// "Sys" out of the APK on first launch, but nothing else in this build
// puts Data/Sys into the APK, so the extraction silently produced an
// empty tree and the GameCube fonts (Sys/GC/font_western.bin and
// Sys/GC/font_japanese.bin) never loaded. This task copies only
// Data/Sys (not the rest of the Data directory) into a generated assets
// directory registered in sourceSets above, so the merged assets contain
// exactly the "Sys/..." layout the extraction code expects.
val stageSysAssets by tasks.registering(Copy::class) {
    from(file("../../../Data/Sys"))
    into(file("build/generated/sysAssets/Sys"))
}

// CryOfAbyssTEAM: the XMB home Background "Default" visual — the
// original XMB home-waves recording, recolored Midnight Navy and
// motion-interpolated to 60 fps. Like the signing keystore and the
// overlay art packs, the animated WebP ships in the repo as base64
// text (xmb_waves/xmb_waves_navy.webp.b64) so it can be maintained
// as text; this task decodes it into the generated res directory
// registered in sourceSets above, where it becomes
// R.raw.xmb_waves_navy.
val stageXmbWavesAsset by tasks.registering {
    val packFile = file("xmb_waves/xmb_waves_navy.webp.b64")
    inputs.file(packFile)
    val outFile = file("build/generated/xmbRes/raw/xmb_waves_navy.webp")
    outputs.file(outFile)
    doLast {
        outFile.parentFile.mkdirs()
        outFile.writeBytes(Base64.getMimeDecoder().decode(packFile.readText()))
    }
}

tasks.named("preBuild") {
    dependsOn(unpackGcUiAssets, unpackWiiUiAssets, unpackClassicUiAssets, unpackUgUiAssets, stageSysAssets, stageXmbWavesAsset)
}
