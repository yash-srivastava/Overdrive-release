import com.android.build.api.instrumentation.*
import org.objectweb.asm.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import javax.net.ssl.HttpsURLConnection

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val openh264Version = "2.6.0"

// Private overlay: present only in official-build checkouts (gitignored here).
// When present, its sources/resources/assets/native code join the main source set
// and replace the public no-op stubs in src/oss.
val privateApp = rootProject.file("private/app")
val hasPrivateOverlay = File(privateApp, "src/main").isDirectory
val officialProps = Properties().apply {
    val f = rootProject.file("private/official.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun officialProp(key: String): String =
    ((project.findProperty(key) as? String) ?: officialProps.getProperty(key, "")).trim()
// Release signing: environment variables (CI), else private/signing.properties (local official
// builds, gitignored in both repos). Neither present -> unsigned-key release config as before.
val signingProps = Properties().apply {
    val f = rootProject.file("private/signing.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun signingValue(env: String, key: String, fallback: String): String =
    System.getenv(env) ?: signingProps.getProperty(key) ?: fallback

// lv2-contribcore: a trusted contributor signs debug builds with the shared contributor key, so the official
// OverDrive Launcher runs with them. Set all three in local.properties or as Gradle properties (-P or
// ~/.gradle/gradle.properties); never commit the keystore or its password:
//   overdrive.contributor.keystore=/path/to/contributor.jks
//   overdrive.contributor.alias=contributor
//   overdrive.contributor.passwordFile=/path/to/password.txt   (one line; the key's password is the store's)
// Without them, debug builds keep the machine's debug key.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun contributorProp(key: String): String? =
    ((project.findProperty(key) as? String) ?: localProps.getProperty(key))?.trim()?.takeIf { it.isNotEmpty() }
fun contributorFile(key: String): File? = contributorProp(key)?.let { p ->
    File(if (p.startsWith("~/")) System.getProperty("user.home") + p.substring(1) else p).let {
        if (it.isAbsolute) it else rootProject.file(p)
    }
}
val contributorKeystore = contributorFile("overdrive.contributor.keystore")
val contributorAlias = contributorProp("overdrive.contributor.alias")
val contributorPasswordFile = contributorFile("overdrive.contributor.passwordFile")
val contributorSigning = contributorKeystore != null || contributorAlias != null || contributorPasswordFile != null
if (contributorSigning) {
    if (contributorKeystore == null || contributorAlias == null || contributorPasswordFile == null) {
        throw GradleException("Contributor signing needs overdrive.contributor.keystore, .alias and .passwordFile")
    }
    if (!contributorKeystore.isFile) throw GradleException("No contributor keystore at $contributorKeystore")
    if (!contributorPasswordFile.isFile) throw GradleException("No contributor password file at $contributorPasswordFile")
}
// lv2-contribcore: whether this build carries the launcher (the private overlay's :launcher); see the rails broker.
val carriesLauncher = rootProject.findProject(":launcher") != null

// Source provenance baked into every APK: public and private commits, plus whether either tree was dirty.
fun gitOut(dir: File, vararg args: String): String? = try {
    val p = ProcessBuilder(listOf("git", "-C", dir.path) + args).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText().trim()
    if (p.waitFor() == 0) out else null
} catch (e: Exception) { null }
fun gitSha(dir: File): String = gitOut(dir, "rev-parse", "HEAD")?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: ""
fun gitDirty(dir: File): Boolean = gitOut(dir, "status", "--porcelain", "--untracked-files=no")?.isNotEmpty() ?: false
val sourceSha = gitSha(rootProject.projectDir)
val privateSha = if (hasPrivateOverlay) gitSha(rootProject.file("private")) else ""
val sourceDirty = gitDirty(rootProject.projectDir)
val privateDirty = hasPrivateOverlay && gitDirty(rootProject.file("private"))

// SafeKeep sign-in app IDs for official builds: safekeep-oauth.properties at the repo root
// (gitignored) or -P / ~/.gradle/gradle.properties overrides.
// Empty in source builds, where users enter their own app registration instead.
val safeKeepOAuth = Properties().apply {
    val f = listOf(rootProject.file("safekeep-oauth.properties"), rootProject.file("private/safekeep-oauth.properties"))
        .firstOrNull { it.isFile }
    f?.inputStream()?.use { load(it) }
}
fun safeKeepOAuthField(key: String): String {
    val v = ((project.findProperty(key) as? String) ?: safeKeepOAuth.getProperty(key, "")).trim()
    return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

// Auto-download OpenH264 from Cisco's official binary releases
tasks.register("downloadOpenH264") {
    val openh264Dir = file("src/main/cpp/openh264")
    
    doLast {
        // Pins are for Cisco's unmodified 2.6.0 Android ARM64 binary. Keep the
        // download and cached build input tied to the same reviewed release.
        val archiveSha256 = "c702d68c9c8db492a43c1d73a497cea5f31ae5d23e330dcb13bd28cab1dbbf2a"
        val librarySha256 = "4d9bc54d2d38e53eb7bd551ec61acb8ad8320d8b957bda751cfdbdcbfabc3b07"
        val archiveBytes = 496662L
        val libraryBytes = 1276136L

        fun verifyInput(input: File, expectedBytes: Long, expectedSha256: String) {
            if (!Files.isRegularFile(input.toPath(), LinkOption.NOFOLLOW_LINKS)
                || input.length() != expectedBytes) {
                throw GradleException("Unexpected OpenH264 input type or size: ${input.name}")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            input.inputStream().use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val actual = digest.digest().joinToString("") {
                (it.toInt() and 0xff).toString(16).padStart(2, '0')
            }
            if (actual != expectedSha256) {
                throw GradleException("OpenH264 SHA-256 mismatch: ${input.name}")
            }
        }

        // Only arm64-v8a is packaged for BYD cars.
        val abiMap = mapOf(
            "arm64-v8a" to "https://ciscobinary.openh264.org/libopenh264-${openh264Version}-android-arm64.8.so.bz2"
            // Removed armeabi-v7a to reduce APK size
        )
        
        abiMap.forEach { (abi, url) ->
            val libDir = file("${openh264Dir}/lib/${abi}")
            libDir.mkdirs()
            
            val soFile = file("${libDir}/libopenh264.so")
            if (Files.exists(soFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                verifyInput(soFile, libraryBytes, librarySha256)
            } else {
                println("Downloading OpenH264 ${openh264Version} for ${abi}...")
                val stagingDir = Files.createTempDirectory(libDir.toPath(), ".openh264-").toFile()
                try {
                    val bzFile = File(stagingDir, "download.so.bz2")
                    val unpacked = File(stagingDir, "libopenh264.so")
                    val connection = URI(url).toURL().openConnection() as HttpsURLConnection
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 15000
                    connection.readTimeout = 15000
                    try {
                        if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                            throw GradleException("OpenH264 download returned HTTP ${connection.responseCode}; redirects are not accepted")
                        }
                        connection.inputStream.use { input ->
                            bzFile.outputStream().use { output ->
                                val buffer = ByteArray(8192)
                                var total = 0L
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    if (total > archiveBytes) {
                                        throw GradleException("OpenH264 download exceeds the expected archive size")
                                    }
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                    } finally {
                        connection.disconnect()
                    }
                    verifyInput(bzFile, archiveBytes, archiveSha256)
                    ant.invokeMethod("bunzip2", mapOf("src" to bzFile.absolutePath, "dest" to unpacked.absolutePath))
                    verifyInput(unpacked, libraryBytes, librarySha256)
                    Files.move(
                        unpacked.toPath(), soFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    println("✓ OpenH264 verified for ${abi}")
                } finally {
                    if (!stagingDir.deleteRecursively()) {
                        throw GradleException("Could not clean OpenH264 staging directory: ${stagingDir.name}")
                    }
                }
            }
        }
        
        // Download headers from Cisco's GitHub
        val includeDir = file("${openh264Dir}/include/wels")
        includeDir.mkdirs()
        listOf("codec_api.h", "codec_app_def.h", "codec_def.h", "codec_ver.h").forEach { h ->
            val f = file("${includeDir}/${h}")
            if (!f.exists()) {
                try {
                    ant.invokeMethod("get", mapOf(
                        "src" to "https://raw.githubusercontent.com/cisco/openh264/v${openh264Version}/codec/api/wels/${h}",
                        "dest" to f.absolutePath
                    ))
                } catch (e: Exception) { }
            }
        }
    }
}

tasks.matching { it.name.contains("CMake") || it.name.contains("ExternalNative") }.configureEach {
    dependsOn("downloadOpenH264", "downloadOpenCV", "verifyFastCam")
}

// Hebrew: Android/Java still match the legacy `iw` qualifier. AppCompat already
// ships a sparse values-iw, which WINS over our values-he and leaves the UI
// in English. Mirror values-he into a generated values-iw overlay.
val hebrewIwResDir = layout.buildDirectory.dir("generated/res/iwAlias")
val syncHebrewIwResources by tasks.registering(Sync::class) {
    from("src/main/res/values-he")
    into(hebrewIwResDir.map { it.dir("values-iw") })
}
tasks.configureEach {
    if (name == "preBuild" || name.endsWith("PreBuild")
        || (name.contains("Merge") && name.contains("Resources"))
        || (name.startsWith("map") && name.contains("SourceSet"))) {
        dependsOn(syncHebrewIwResources)
    }
}

// OpenCV-mobile version for surveillance module (minimal build, ~3MB vs ~20MB)
// https://github.com/nihui/opencv-mobile
val opencvMobileVersion = "4.10.0"

// SECURITY (run-2 fix): SHA-256 pin for the opencv-mobile android zip. Any
// successfully downloaded zip MUST match this digest before extraction —
// a substituted artifact would be statically linked into libsurveillance.so.
// The upstream v4.10.0 asset is currently absent (404), in which case the build
// keeps its existing no-OpenCV fallback; a *successful* download with an empty
// or mismatching pin fails closed instead of building unverified code.
// Maintainers: set this to the SHA-256 of the reviewed opencv-mobile release zip.
val opencvMobileZipSha256 = ""
tasks.register("downloadOpenCV") {
    val opencvDir = file("src/main/cpp/opencv")
    
    doLast {
        val libDir = file("${opencvDir}/lib/arm64-v8a")
        libDir.mkdirs()
        val includeDir = file("${opencvDir}/include")
        
        // opencv-mobile uses static library (.a)
        val staticLib = file("${libDir}/libopencv_core.a")
        
        if (!staticLib.exists()) {
            println("Downloading opencv-mobile ${opencvMobileVersion} for Android...")
            
            // Correct URL format: /releases/download/vVERSION/
            val zipUrl = "https://github.com/nihui/opencv-mobile/releases/download/v${opencvMobileVersion}/opencv-mobile-${opencvMobileVersion}-android.zip"
            val zipFile = file("${opencvDir}/opencv-mobile-android.zip")
            
            try {
                // Download opencv-mobile
                println("Downloading from: $zipUrl")
                ant.invokeMethod("get", mapOf(
                    "src" to zipUrl,
                    "dest" to zipFile.absolutePath
                ))
                
                if (zipFile.exists() && zipFile.length() > 100000) {
                    // SECURITY (run-2 fix): digest gate before any byte is extracted.
                    val digest = MessageDigest.getInstance("SHA-256")
                    zipFile.inputStream().use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                    val actual = digest.digest().joinToString("") {
                        (it.toInt() and 0xff).toString(16).padStart(2, '0')
                    }
                    if (opencvMobileZipSha256.isBlank() || actual != opencvMobileZipSha256) {
                        zipFile.delete()
                        throw GradleException(
                            "SECURITY: opencv-mobile zip SHA-256 mismatch (got $actual). " +
                            "Refusing to link unverified native code. Set opencvMobileZipSha256 " +
                            "to the reviewed artifact's digest or restore a vendored copy."
                        )
                    }
                    println("✓ opencv-mobile zip digest verified")
                    println("Extracting opencv-mobile (${zipFile.length() / 1024 / 1024}MB)...")
                    
                    ant.invokeMethod("unzip", mapOf(
                        "src" to zipFile.absolutePath,
                        "dest" to opencvDir.absolutePath
                    ))
                    
                    // List extracted contents for debugging
                    opencvDir.listFiles()?.forEach { println("  Found: ${it.name}") }
                    
                    // opencv-mobile extracts to opencv-mobile-VERSION-android/
                    val extractedDir = file("${opencvDir}/opencv-mobile-${opencvMobileVersion}-android")
                    
                    if (extractedDir.exists()) {
                        // Copy arm64-v8a static libs
                        val extractedLibDir = file("${extractedDir}/arm64-v8a/lib")
                        if (extractedLibDir.exists()) {
                            extractedLibDir.listFiles()?.forEach { f ->
                                println("  Copying lib: ${f.name}")
                                f.copyTo(file("${libDir}/${f.name}"), overwrite = true)
                            }
                            println("✓ opencv-mobile libraries copied")
                        } else {
                            println("⚠ Lib dir not found: ${extractedLibDir}")
                        }
                        
                        // Copy headers
                        val extractedInclude = file("${extractedDir}/arm64-v8a/include")
                        if (extractedInclude.exists()) {
                            if (includeDir.exists()) includeDir.deleteRecursively()
                            extractedInclude.copyRecursively(includeDir, overwrite = true)
                            println("✓ opencv-mobile headers copied")
                        } else {
                            println("⚠ Include dir not found: ${extractedInclude}")
                        }
                        
                        // Cleanup
                        zipFile.delete()
                        extractedDir.deleteRecursively()
                        
                        println("✓ opencv-mobile ${opencvMobileVersion} installed (~3MB vs ~20MB)")
                    } else {
                        println("⚠ Extracted dir not found: ${extractedDir}")
                        println("  Available: ${opencvDir.listFiles()?.map { it.name }}")
                    }
                } else {
                    println("⚠ Download failed or file too small: ${zipFile.length()} bytes")
                }
            } catch (e: Exception) {
                println("⚠ opencv-mobile download failed: ${e.message}")
                e.printStackTrace()
            }
        } else {
            println("✓ opencv-mobile found at ${libDir}")
        }
    }
}

// Check surveillance dependencies before build
tasks.register("checkSurveillanceDeps") {
    dependsOn("downloadOpenCV", "verifyFastCam")
}

// Ensure fast_cam precompiled binaries are present before CMake build
tasks.register("verifyFastCam") {
    // SECURITY (run-2 fix): the fast_cam binaries are git-TRACKED and pinned by
    // SHA-256. The old task fetched a mutable tarball from a third-party GitHub
    // release with only a length>1000 gate and copied it verbatim into
    // jniLibs/assets (packaged into the APK and executed on device). There is no
    // network fallback anymore: if a pinned file is missing or its digest does
    // not match, the build fails and the file must be restored from git.
    val jniLib = file("src/main/jniLibs/arm64-v8a/libfast_cam_client.so")
    val assetBin = file("src/main/assets/dilink5/fast_cam_capture")
    val header = file("src/main/cpp/include/fast_cam_bridge.h")

    val expected = mapOf(
        jniLib to "a00600f5545832fa533bd8199bf1b8ebb462988d8a453052c2f772246d699df7",
        assetBin to "8ac709ce9b889e7f93f39519a695c66f0f65bb4022f9b2abf9c8f5c403239e5d",
        header to "29b492c5d0a32f34424a4d88c58ac4f2637d08d3904b653ba2aa2bccb05d8d2f"
    )

    fun sha256Of(f: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    doLast {
        for ((f, expectedHash) in expected) {
            if (!f.isFile) {
                throw GradleException(
                    "SECURITY: pinned fast_cam artifact is missing: ${f.path}. " +
                    "Restore it from git (git checkout -- ${f.path}); network download is disabled."
                )
            }
            val actual = sha256Of(f)
            if (actual != expectedHash) {
                throw GradleException(
                    "SECURITY: fast_cam artifact ${f.name} SHA-256 mismatch: expected $expectedHash, got $actual. " +
                    "Do not build with unverified binaries; restore from git."
                )
            }
        }
        println("✓ fast_cam pinned binaries verified (SHA-256)")
    }
}


// Keep the source compatibility symlink required by CONTRIBUTING, while packaging
// the canonical web/shared tree once. Depending on the producer (rather than
// another preBuild sibling) ensures fast_cam_capture is staged after extraction.
val packagedMainAssetsDir = layout.buildDirectory.dir("generated/packaged-assets/main")
val preparePackagedMainAssets = tasks.register<Sync>("preparePackagedMainAssets") {
    dependsOn("verifyFastCam")
    from("src/main/assets") {
        exclude("web/local/shared", "web/local/shared/**")
    }
    if (hasPrivateOverlay) from(File(privateApp, "src/main/assets"))
    else from("src/oss/assets")
    into(packagedMainAssetsDir)
}

// AGP turns asset source directories into plain paths and does not retain a
// TaskProvider's producer dependency. Order every variant's actual merge
// explicitly, so packaging cannot run before Sync creates its input files.
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(preparePackagedMainAssets)
    }
}

// Unit packaging contracts inspect the same staged bytes that Android consumes.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(preparePackagedMainAssets)
    systemProperty("overdrive.packagedMainAssetsDir", packagedMainAssetsDir.get().asFile.absolutePath)
    // CI keeps no test reports, so print the assertion message of a failed test.
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}


// Task to extract web assets to /data/local/tmp/web on device
// Run: ./gradlew :app:extractWebAssets
tasks.register("extractWebAssets") {
    description = "Extracts web assets from APK to /data/local/tmp/web on connected device"
    group = "deployment"
    
    doLast {
        val webSrcDir = file("src/main/assets/web")
        if (!webSrcDir.exists()) {
            println("⚠ No web assets found at ${webSrcDir}")
            return@doLast
        }
        
        println("Extracting web assets to device...")
        
        // Create target directory
        exec {
            commandLine("adb", "shell", "mkdir", "-p", "/data/local/tmp/web/shared")
        }
        exec {
            commandLine("adb", "shell", "mkdir", "-p", "/data/local/tmp/web/local")
        }
        
        // Push files. The device path has to use forward slashes whatever the
        // host separator is, or a Windows run pushes files literally named
        // "local\live-view.html" and never updates the real nested ones.
        webSrcDir.walkTopDown().filter { it.isFile }.forEach { file ->
            val relativePath = file.relativeTo(webSrcDir).invariantSeparatorsPath
            val targetPath = "/data/local/tmp/web/${relativePath}"
            println("  → ${relativePath}")
            exec {
                commandLine("adb", "push", file.absolutePath, targetPath)
            }
        }
        
        println("✓ Web assets extracted to /data/local/tmp/web/")
    }
}

android {
    signingConfigs {
        create("release") {
            storeFile = file(signingValue("KEYSTORE_FILE", "storeFile", "release.jks"))
            storePassword = signingValue("KEYSTORE_PASSWORD", "storePassword", "")
            keyPassword = signingValue("KEY_PASSWORD", "keyPassword", "")
            keyAlias = signingValue("KEY_ALIAS", "keyAlias", "key0")
        }
        if (contributorSigning) {
            create("contributor") {
                val password = contributorPasswordFile!!.readText().trim()
                storeFile = contributorKeystore
                storePassword = password
                keyAlias = contributorAlias
                keyPassword = password
            }
        }
    }
    namespace = "com.overdrive.app"
    compileSdk = 36
    useLibrary("android.car", false)

    sourceSets {
        getByName("main") {
            res.srcDir(hebrewIwResDir)
            // The merge-task dependency above produces this directory before
            // AGP reads it; variant overlays remain unchanged.
            assets.setSrcDirs(listOf(packagedMainAssetsDir))
            if (hasPrivateOverlay) {
                java.srcDir(File(privateApp, "src/main/java"))
                aidl.srcDir(File(privateApp, "src/main/aidl"))
                res.srcDir(File(privateApp, "src/main/res"))
            } else {
                java.srcDir("src/oss/java")
                res.srcDir("src/oss/res")
                jniLibs.srcDir("src/oss/jniLibs")
            }
        }
        getByName("test") {
            if (hasPrivateOverlay) java.srcDir(File(privateApp, "src/test/java"))
        }
        getByName("androidTest") {
            if (hasPrivateOverlay) java.srcDir(File(privateApp, "src/androidTest/java"))
        }
    }
    buildToolsVersion = "36.0.0"
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.overdrive.app"
        // minSdk=28 required for Image.getHardwareBuffer() — the ImageReader
        // zero-copy camera path uses it to bypass SurfaceFlinger throttling.
        // targetSdk pinned at 25 to keep app_process daemon behavior stable
        // (newer targetSdks tighten background restrictions).
        minSdk = 28
        targetSdk = 25
        // Release identity is the build's TRUE self-identity (BuildConfig), used
        // by AppUpdater.getInstalledVersion() => "<channel>-v<versionName>" and
        // every surface that falls back to it (About row, post-update toast,
        // /status when VERSION_FILE is absent). It MUST track the real shipped
        // release, otherwise BuildConfig goes stale against the GitHub builds
        // (the "About shows 26.0 / version mismatch" class of bugs). Driven by
        // Gradle properties so the release/braveheart pipeline stamps the real
        // value (e.g. `-PoverdriveVersionName=27.4 -PoverdriveVersionCode=12`)
        // without a source edit per release; the defaults track the current
        // rolling head so a plain local build is still accurate.
        versionCode = (project.findProperty("overdriveVersionCode") as? String)?.toIntOrNull() ?: 249
        versionName = (project.findProperty("overdriveVersionName") as? String) ?: "73.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        
        // Note: abiFilters removed - using splits.abi instead for size optimization

        // lv2-contribcore: the rails broker's permission (AndroidManifest.xml). A build that carries no launcher leaves
        // it empty, so the official launcher, signed with another key, can bind; the broker checks each caller itself.
        manifestPlaceholders["railsBrokerPermission"] = if (carriesLauncher) "com.overdrive.permission.LAUNCHER_RAILS" else ""
        // lv2-contribaudit: the same switch for the home's broadcasts (HomeFront), which then take the official
        // launcher's word by its PendingIntent; an official build compiles that path out.
        buildConfigField("boolean", "CARRIES_LAUNCHER", "$carriesLauncher")

        externalNativeBuild { cmake { cppFlags += "-std=c++17" } }

        // Default diagnostics fields (overridden per buildType). LOG_CAPTURE gates the
        // in-app log-upload UI; LOG_UPLOAD_URL is the Cloudflare Worker endpoint. Both
        // OFF/empty by default (release/debug); braveheart flips them on. Restored from
        // the working build's generated BuildConfig (default-config fields).
        buildConfigField("boolean", "LOG_CAPTURE", "false")
        buildConfigField("String", "SOURCE_SHA", "\"$sourceSha\"")
        buildConfigField("String", "PRIVATE_SHA", "\"$privateSha\"")
        // #1700: VLESS proxy credentials (Safe-encrypted) come only from the private overlay's
        // official.properties; the open-source build has none and the proxy stays off.
        for ((field, key) in listOf(
            "VLESS_SERVER_ENC" to "vlessServerEnc", "VLESS_PORT_ENC" to "vlessPortEnc",
            "VLESS_UUID_ENC" to "vlessUuidEnc", "VLESS_SHORT_ID_ENC" to "vlessShortIdEnc",
            "VLESS_PUBLIC_KEY_ENC" to "vlessPublicKeyEnc", "VLESS_SNI_ENC" to "vlessSniEnc",
        )) buildConfigField("String", field, "\"${officialProp(key)}\"")
        buildConfigField("boolean", "SOURCE_DIRTY", "$sourceDirty")
        buildConfigField("boolean", "PRIVATE_DIRTY", "$privateDirty")
        buildConfigField("String", "LOG_UPLOAD_URL", "\"\"")
        // Hard-off for the in-car DiLink 5 BYD Cloud keep-alive poller in this
        // release. A future build must deliberately flip this before the
        // independent runtime config gate can enable network polling.
        buildConfigField("boolean", "DI5_CLOUD_KEEPALIVE_POLLER_ENABLED", "false")
        buildConfigField("String", "SAFEKEEP_GOOGLE_CLIENT_ID", safeKeepOAuthField("safekeep.google.clientId"))
        buildConfigField("String", "SAFEKEEP_GOOGLE_CLIENT_SECRET", safeKeepOAuthField("safekeep.google.clientSecret"))
        buildConfigField("String", "SAFEKEEP_MICROSOFT_CLIENT_ID", safeKeepOAuthField("safekeep.microsoft.clientId"))
        buildConfigField("String", "SAFEKEEP_DROPBOX_APP_KEY", safeKeepOAuthField("safekeep.dropbox.appKey"))
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    lint {
        // This stops the build from failing due to the old targetSdk 28
        checkReleaseBuilds = false
        abortOnError = false
        disable += "ExpiredTargetSdkVersion"
    }
    
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            // Enable minification and shrinking for release builds
            isMinifyEnabled = true
            isShrinkResources = true
            
            // Auto-detect if DaemonLogConfig has any logging flags enabled.
            // When ALL flags are false (production): include proguard-rules-strip-logs.pro
            //   → R8 strips all log calls from bytecode
            // When ANY flag is true (debug build): exclude proguard-rules-strip-logs.pro
            //   → log calls stay in bytecode, DaemonLogConfig controls which tags write to disk
            val logConfigFile = file("src/main/java/com/overdrive/app/logging/DaemonLogConfig.java")
            val loggingEnabled = if (logConfigFile.exists()) {
                val content = logConfigFile.readText()
                val enableAllMatch = Regex("""public static final boolean ENABLE_ALL\s*=\s*true""").containsMatchIn(content)
                val anyFlagTrue = Regex("""public static final boolean (?!ANY_LOGGING_ENABLED)\w+\s*=\s*true""").containsMatchIn(content)
                enableAllMatch || anyFlagTrue
            } else false
            
            val proguardFilesList = mutableListOf(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                file("proguard-rules.pro")
            )
            if (loggingEnabled) {
                // Logging enabled: do NOT include strip-logs → log calls survive R8
                println("⚠ DaemonLogConfig: Logging ENABLED — DaemonLogger file logging kept, console still stripped")
            } else {
                // Production: include strip-logs → R8 removes all log calls
                proguardFilesList.add(file("proguard-rules-strip-logs.pro"))
            }
            // Console logging (android.util.Log, System.out/err) is ALWAYS stripped in
            // release builds, independent of the DaemonLogConfig file-logging flags above.
            // (loggingEnabled only governs DaemonLogger FILE logging via strip-logs.)
            // Optional: this ruleset is not part of the open-source tree, so only add it
            // when present. Without it the build still succeeds — console calls simply
            // survive R8 instead of being stripped.
            val stripConsole = File(privateApp, "proguard-rules-strip-console.pro")
            if (stripConsole.exists()) proguardFilesList.add(stripConsole)
            proguardFiles(*proguardFilesList.toTypedArray())
            
            signingConfig = signingConfigs.getByName("release")
            
            // Update channel: "alpha" for release builds (checks alpha tag on GitHub)
            buildConfigField("String", "UPDATE_CHANNEL", "\"alpha\"")
        }
        debug {
            isMinifyEnabled = false
            // lv2-contribcore: the contributor key when it is set up locally (see contributorSigning above)
            if (contributorSigning) signingConfig = signingConfigs.getByName("contributor")

            // Debug builds match the active braveheart channel
            buildConfigField("String", "UPDATE_CHANNEL", "\"braveheart\"")
        }
        // Braveheart: the rolling/bleeding-edge channel, shipped as a RELEASE build but
        // with diagnostics ON so braveheart customers can upload complete per-daemon
        // logs. initWith(release) inherits minify/shrink/signing; we reset proguardFiles
        // to the base rules WITHOUT the log-stripping file so logcat + DaemonLogger file
        // calls survive R8 regardless of DaemonLogConfig flags.
        create("braveheart") {
            initWith(getByName("release"))
            // initWith copies release's proguardFiles (which may include strip-logs).
            // Reset and re-add ONLY the base rules — WITHOUT strip-logs — so logging
            // survives R8 in braveheart. (proguard-rules.pro has no log-stripping rules.)
            setProguardFiles(emptyList<Any>())
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                file("proguard-rules.pro")
            )
            // Release signing carries over via initWith; set explicitly so a future
            // release-block change can't silently drop it.
            signingConfig = signingConfigs.getByName("release")
            // Rolling channel + diagnostics on.
            buildConfigField("String", "UPDATE_CHANNEL", "\"braveheart\"")
            buildConfigField("boolean", "LOG_CAPTURE", "true")
            // Cloudflare Worker that stashes an uploaded daemon log and returns a short
            // retrieval code. Supplied at build time (-PoverdriveLogUploadUrl=…) rather
            // than hardcoded, so this tree carries no deployment-specific endpoint.
            // Empty → the in-app log upload is disabled, same as release/debug.
            buildConfigField("String", "LOG_UPLOAD_URL",
                "\"${officialProp("overdriveLogUploadUrl")}\"")
        }
    }
    
    // Split APKs by ABI - creates smaller APKs per architecture
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")  // Only arm64 for BYD
            isUniversalApk = false  // Don't create universal APK
        }
    }
    
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    sourceSets {
        getByName("main") {
            // Tell Gradle to pick up .so files from your custom download folder
            jniLibs.srcDirs("src/main/cpp/openh264/lib")
        }
    }
    kotlinOptions { jvmTarget = "11" }
    
    packaging {
        resources {
            excludes += listOf(
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
                "META-INF/NOTICE.md",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/INDEX.LIST",
                "META-INF/*.kotlin_module"
            )
            // Both paho.mqttv3 and paho.mqttv5 jars ship the same i18n
            // bundle.properties — pick first to silence the merge conflict.
            // The file is OSGi metadata, never read at runtime in our setup.
            pickFirsts += listOf(
                "bundle.properties"
            )
        }
        // Exclude unnecessary native libs from dependencies
        jniLibs {
            // CRITICAL: Compresses .so files in the APK (saves ~20MB+)
            useLegacyPackaging = true

            // libtailscale.so is a UPX-packed Android executable intentionally
            // disguised as a JNI library so PackageManager extracts it. Running
            // llvm-strip after UPX rewrites the tested payload and removes UPX's
            // integrity metadata, so package this one file byte-for-byte.
            keepDebugSymbols += "**/libtailscale.so"
            // libwireguard.so (wgproxy) is UPX-packed the same way
            keepDebugSymbols += "**/libwireguard.so"

            // Keep only arm64-v8a (You already have this, but good to keep)
            excludes += listOf(
                "lib/armeabi-v7a/**",
                "lib/x86/**",
                "lib/x86_64/**"
            )
        }
    }
}

/*
 * BYD SDK Stubs Architecture:
 * 
 * The classes in android.hardware.bydauto.* are compile-time stubs that allow
 * the code to compile without the actual BYD SDK JAR.
 * 
 * At runtime on BYD devices:
 * - The real BYD SDK classes are loaded by the boot classloader (higher priority)
 * - Our managers (RadarManager, BodyworkManager) use REFLECTION to get instances
 * - Class.forName() returns the real class from the system framework, not our stub
 * - The stubs in our APK are never actually instantiated
 * 
 * This works because:
 * 1. Boot classloader classes take precedence over app classes
 * 2. We use reflection: Class.forName("android.hardware.bydauto.radar.BYDAutoRadarDevice")
 * 3. getInstance() is called via reflection on the real class
 */

// ── DiLink BYD Auto compile stubs (built from SOURCE, not bundled into APK) ──────────
val bydautoStubsClasses = layout.buildDirectory.dir("bydauto-stubs/classes")
val compileBydautoStubs = tasks.register<JavaCompile>("compileBydautoStubs") {
    source(fileTree(rootProject.file("stubs-bydauto")) { include("android/**/*.java") })
    classpath = files(android.bootClasspath)
    options.release.set(17)
    destinationDirectory.set(bydautoStubsClasses)
}
val bydautoStubsJar = tasks.register<Jar>("bydautoStubsJar") {
    dependsOn(compileBydautoStubs)
    from(bydautoStubsClasses)
    archiveFileName.set("bydauto-stubs.jar")
    destinationDirectory.set(layout.buildDirectory.dir("bydauto-stubs"))
}

dependencies {
    // The glass widget engine (widgets overlay, Widget Builder renderer, glass fonts and strings).
    implementation(project(":glasskit"))
    // Launcher rails contract: the daemon hosts the rails, the app process brokers them.
    implementation(project(":launcher-contracts"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    
    // Navigation
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)
    
    // Lifecycle & ViewModel
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)

    // Onboarding overlay motion. Both were transitive-only (pulled by
    // navigation-fragment + material); declared explicitly so a transitive
    // bump can't drop the edge the onboarding guide depends on.
    //   - dynamicanimation: SpringAnimation for the tip-card settle + wizard
    //     success scale-in (Choreographer-driven, no GL — cheap on Adreno 610).
    //   - transition: AutoTransition / MaterialFadeThrough for stepper + card
    //     content swaps (already used by SettingsFragment, was transitive).
    implementation(libs.androidx.dynamicanimation)
    implementation(libs.androidx.transition)
    
    // QR Code generation
    implementation(libs.zxing.core)

    // MapLibre Native Android — GPU-accelerated vector map renderer (BSD, no key).
    // RoadSense map view: route search + hazard-icon plotting over OpenFreeMap tiles.
    // Pinned to the conservative 11.x line (minSdk 21 << our 28); ships an arm64-v8a
    // .so that rides the existing arm64-only split + useLegacyPackaging path.
    implementation(libs.maplibre.android.sdk)

    // NOTE: ferrostar:core was evaluated for turn-by-turn guidance and REJECTED —
    // 0.51.0 is compiled with Kotlin 2.3.0 (+ drags kotlin-stdlib 2.3.20, newer
    // okhttp/okio) which is incompatible with this project's Kotlin 2.0.21, and it
    // also requires core-library desugaring + a JNA/Rust .so per ABI. Bumping the
    // app-wide Kotlin toolchain for one feature is an unacceptable regression risk.
    // Instead the guidance state machine (Valhalla route parse, off-route detection,
    // step advancement, ETA) is implemented natively in com.overdrive.app.navmap.nav
    // against the Valhalla JSON — no heavy native dep, no toolchain change.
    
    // RTMP streaming client for pushing to MediaMTX
    implementation(libs.rtmp.client)
    
    // ADB client for daemon launching
    implementation(libs.dadb)
    implementation(libs.bouncycastle.bcpkix)
    
    // WebSocket server for zero-latency H.264 streaming
    implementation("org.java-websocket:Java-WebSocket:1.5.4")
    

    
    implementation(libs.androidx.work.runtime.ktx)
    
    // TensorFlow Lite for AI inference. CPU-only (XNNPACK) — GPU delegate
    // intentionally removed: on Adreno 610 (unified-memory SoC) concurrent
    // OpenCL inference and the H.265 hardware encoder share one DDR bus,
    // producing 200–300 ms eglSwapBuffers stalls during recording. CPU
    // inference is the only physical bypass for the bandwidth contention.
    // See YoloDetector.kt for the full mechanism comment.
    // LiteRT 1.x is the same runtime under its new coordinates (package org.tensorflow.lite
    // unchanged). From this line on, XNNPACK also runs convolutions with INT8 weights and
    // float activations, which is what the shipped yolo26n is made of.
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    if (hasPrivateOverlay) {
        // Custom Layouts (private overlay): one-time bake of the user's car into cached sprites.
        implementation("com.google.android.filament:filament-android:1.75.1")
        implementation("com.google.android.filament:gltfio-android:1.75.1")
        // The car sprite baker (private overlay), shared by Custom Layouts and the launcher.
        implementation(project(":carbaker"))
    }
    implementation("com.google.ai.edge.litert:litert-support:1.4.2")
    
    // OkHttp for Telegram HTTP client with proxy support
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    
    // Encrypted SharedPreferences for secure token/owner storage
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // SafeKeep SMB2/3 destination (pure Java; shares the existing Bouncy Castle dependency).
    implementation("com.hierynomus:smbj:0.14.0")
    // SafeKeep SFTP destination (pure Java, BSD-style licence, no mandatory dependencies).
    implementation("com.github.mwiede:jsch:2.28.8")
    // SafeKeep age encryption uses Tink's X25519/HKDF. Already on the runtime classpath at this
    // exact version via security-crypto; declared so it is visible at compile time.
    implementation("com.google.crypto.tink:tink-android:1.8.0")
    
    // H2 Database - Pure Java embedded SQL (no native dependencies, no .so files)
    // Works for UID 2000 because it's 100% Java bytecode - no Android framework needed
    implementation("com.h2database:h2:2.2.224")

    // Eclipse Paho MQTT - Pure Java MQTT client (no native dependencies)
    // mqttv3 used by HA/Mosquitto publish path (MqttPublisherService).
    // mqttv5 used by BydCloudMqttSubscriber — BYD's EMQ broker only pushes
    // vehicleInfo events to MQTT v5 subscribers; v3.1.1 connects fine but
    // gets zero messages.  The two lib jars use different packages so they
    // coexist cleanly.
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
    implementation("org.eclipse.paho:org.eclipse.paho.mqttv5.client:1.2.5")

    testImplementation(libs.junit)
    // Android's mockable org.json stubs throw in local JVM tests.
    testImplementation("org.json:json:20231013")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    // Compile against BYD Auto stubs without bundling dummy mocks into APK classes.dex
    compileOnly(files(bydautoStubsJar.flatMap { it.archiveFile }))
    testImplementation(files(bydautoStubsJar.flatMap { it.archiveFile }))
}


// lv2-bundle ──────────────────────────────────────────────────────────────────────────────────────────────────────
// Official builds carry the launcher APK as an asset (assets/launcher/launcher.apk), with its version code, name,
// size and SHA-256 recorded beside it (assets/launcher/launcher.properties), so core compares versions without
// opening the APK. A debug app carries the debug launcher; release and braveheart carry the release one. Each is
// signed like the app (core refuses one that is not). -PlauncherBundleBuildType=debug|release overrides the pick.
// The open-source build has no :launcher and carries none.
abstract class BundleLauncherApk : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Input
    abstract val launcherBuildType: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun bundle() {
        val dir = apkDirectory.get().asFile
        val metadata = File(dir, "output-metadata.json")
        if (!metadata.isFile) throw GradleException("No launcher APK metadata at $metadata")
        @Suppress("UNCHECKED_CAST")
        val elements = ((groovy.json.JsonSlurper().parse(metadata) as Map<String, Any?>)["elements"]
            as? List<Map<String, Any?>>).orEmpty()
        val element = elements.firstOrNull { e ->
            @Suppress("UNCHECKED_CAST")
            (e["filters"] as? List<Map<String, Any?>>).orEmpty().any { it["value"] == "arm64-v8a" }
        } ?: elements.singleOrNull() ?: throw GradleException("No arm64-v8a launcher APK in $metadata")
        val apk = File(dir, element["outputFile"] as String)
        if (!apk.isFile) throw GradleException("Launcher APK missing: $apk")
        if (apk.name.contains("-unsigned")) {
            throw GradleException("The ${launcherBuildType.get()} launcher is unsigned; configure the app's release " +
                "signing (KEYSTORE_FILE or private/signing.properties) so the launcher is signed like the app")
        }
        val versionCode = (element["versionCode"] as Number).toInt()
        val versionName = (element["versionName"] as? String)?.takeIf { it.isNotBlank() } ?: versionCode.toString()
        val digest = MessageDigest.getInstance("SHA-256")
        apk.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val sha = digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val out = File(outputDirectory.get().asFile, "launcher")
        outputDirectory.get().asFile.deleteRecursively()
        out.mkdirs()
        apk.copyTo(File(out, "launcher.apk"), overwrite = true)
        File(out, "launcher.properties").writeText(
            "versionCode=$versionCode\nversionName=$versionName\nsha256=$sha\nsize=${apk.length()}\n" +
                "buildType=${launcherBuildType.get()}\n"
        )
    }
}

// The library modules (:glasskit, :launcher-contracts, :carbaker) have no braveheart build type: braveheart, and
// release with it (their native build is shared), resolve them as release.
android.buildTypes.getByName("braveheart").matchingFallbacks += listOf("release")

val bundledLauncher = rootProject.findProject(":launcher")
if (bundledLauncher != null) {
    androidComponents {
        onVariants { variant ->
            val launcherType = (project.findProperty("launcherBundleBuildType") as? String)
                ?: if (variant.buildType == "debug") "debug" else "release"
            val cap = variant.name.replaceFirstChar { it.uppercase() }
            val bundleTask = tasks.register<BundleLauncherApk>("bundle${cap}Launcher") {
                // The launcher's own export of its APK (AGP's artifact): Android Studio's builds keep APKs out of
                // build/outputs/apk, where this used to look ("No launcher APK metadata" in the IDE).
                dependsOn("${bundledLauncher.path}:export${launcherType.replaceFirstChar { it.uppercase() }}Apk")
                apkDirectory.set(bundledLauncher.layout.buildDirectory.dir("bundle-export/$launcherType"))
                launcherBuildType.set(launcherType)
                outputDirectory.set(layout.buildDirectory.dir("generated/launcherBundle/${variant.name}"))
            }
            variant.sources.assets?.addGeneratedSourceDirectory(bundleTask, BundleLauncherApk::outputDirectory)
            // Stored, not deflated: the APK is compressed already, and core streams it straight out.
            variant.androidResources.noCompress.add("launcher.apk")
        }
    }
}

// Capture only build-time call sites. Neither message text nor runtime tags enter the recorder.
// Run before shrinking so release log stripping can stay in place.
abstract class DiagnosticSites : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData): Boolean {
        val name = classData.className
        return name.startsWith("com.overdrive.app.") &&
            !name.startsWith("com.overdrive.app.diagnostics.") &&
            !name.startsWith("com.overdrive.app.logging.")
    }

    override fun createClassVisitor(context: ClassContext, next: ClassVisitor): ClassVisitor {
        val caller = context.currentClassData.className.removePrefix("com.overdrive.app.")
        val hooks = "com/overdrive/app/diagnostics/"
        return object : ClassVisitor(Opcodes.ASM9, next) {
            var source = caller.substringAfterLast('.')
            override fun visitSource(file: String?, debug: String?) {
                if (file != null) source = file
                super.visitSource(file, debug)
            }
            override fun visitMethod(flags: Int, method: String, desc: String, sig: String?,
                                     exceptions: Array<out String>?): MethodVisitor {
                val downstream = super.visitMethod(flags, method, desc, sig, exceptions)
                return object : MethodVisitor(Opcodes.ASM9, downstream) {
                    var line = -1
                    var extra = 0
                    override fun visitLineNumber(number: Int, start: Label) {
                        line = number
                        super.visitLineNumber(number, start)
                    }
                    override fun visitMaxs(stack: Int, locals: Int) = super.visitMaxs(stack + extra, locals)
                    override fun visitMethodInsn(op: Int, owner: String, name: String, type: String, iface: Boolean) {
                        if (owner == "android/util/Log" || owner == "com/overdrive/app/logging/DaemonLogger" ||
                            owner == "com/overdrive/app/logging/LogManager" ||
                            (owner == "com/overdrive/app/daemon/CameraDaemon" && name == "log")) {
                            val level = when (name) {
                                "v" -> 0
                                "debug", "d" -> 1
                                "log", "info", "i" -> 2
                                "warn", "w" -> 3
                                "error", "logError", "e" -> 4
                                "wtf" -> 5
                                else -> -1
                            }
                            if (level >= 0 && !(caller == "daemon.CameraDaemon" && method == "log")) {
                                extra = 3
                                val throwable = type.substringBefore(')').endsWith("Ljava/lang/Throwable;")
                                super.visitInsn(if (throwable) Opcodes.DUP else Opcodes.ACONST_NULL)
                                super.visitInsn(Opcodes.ICONST_0 + level)
                                super.visitLdcInsn("$caller#$method@$source:$line")
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, hooks + "DebugTrace", "log",
                                    "(Ljava/lang/Throwable;ILjava/lang/String;)V", false)
                            }
                        }
                        val hook = when (owner) {
                            "java/sql/PreparedStatement" -> when (name + type) {
                                "executeQuery()Ljava/sql/ResultSet;", "executeUpdate()I", "execute()Z",
                                "executeBatch()[I" -> name
                                else -> null
                            }
                            "java/sql/Statement" -> when (name + type) {
                                "executeQuery(Ljava/lang/String;)Ljava/sql/ResultSet;",
                                "executeUpdate(Ljava/lang/String;)I", "execute(Ljava/lang/String;)Z" -> name
                                else -> null
                            }
                            "java/sql/Connection" -> when (name + type) {
                                "commit()V", "rollback()V", "close()V", "setAutoCommit(Z)V",
                                "prepareStatement(Ljava/lang/String;)Ljava/sql/PreparedStatement;" -> name
                                else -> null
                            }
                            "java/sql/DriverManager" -> if (name == "getConnection" &&
                                (type == "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/sql/Connection;" ||
                                 type == "(Ljava/lang/String;)Ljava/sql/Connection;")) name else null
                            "java/net/HttpURLConnection" -> if (name + type == "getResponseCode()I") name else null
                            "okhttp3/Call" -> if (name + type == "execute()Lokhttp3/Response;") name else null
                            "java/io/FileDescriptor" -> if (name + type == "sync()V") name else null
                            "java/nio/channels/FileChannel" -> if (name + type == "force(Z)V") name else null
                            "android/opengl/EGL14" -> if (name + type ==
                                "eglSwapBuffers(Landroid/opengl/EGLDisplay;Landroid/opengl/EGLSurface;)Z") name else null
                            "com/overdrive/app/surveillance/SurveillanceEngineGpu" ->
                                if (name + type == "processFrame([B)V") name else null
                            else -> null
                        }
                        if (hook != null && op != Opcodes.INVOKESPECIAL) {
                            extra = maxOf(1, extra)
                            val receiver = if (op == Opcodes.INVOKESTATIC) "" else "L$owner;"
                            val args = type.substringBefore(')').drop(1)
                            super.visitLdcInsn("$caller#$method@$source:$line")
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hooks + "TimedCalls", hook,
                                "($receiver${args}Ljava/lang/String;)" + type.substringAfter(')'), false)
                        } else super.visitMethodInsn(op, owner, name, type, iface)
                    }
                }
            }
        }
    }
}

androidComponents.onVariants { variant ->
    variant.instrumentation.transformClassesWith(DiagnosticSites::class.java, InstrumentationScope.PROJECT) {}
}
