// The glass widget engine: the built-in glass widgets, the Widget Builder renderer (CustomDoc and
// GlassCustomView), the Barlow faces and the widgets' strings. :app's widgets overlay and the home
// launcher both host it. It knows nothing of either: hosts feed it through the interfaces in
// com.overdrive.glasskit. Keep it lean: the Android framework, androidx.core and the Kotlin stdlib.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// Android can canonicalize Hebrew to the legacy `iw` qualifier, and AppCompat's sparse values-iw
// then wins over values-he. Mirror values-he into a generated values-iw, as :app does.
val hebrewIwResDir = layout.buildDirectory.dir("generated/res/iwAlias")
val syncHebrewIwResources by tasks.registering(Sync::class) {
    from("src/main/res/values-he")
    into(hebrewIwResDir.map { it.dir("values-iw") })
}
tasks.configureEach {
    if (name == "preBuild" || name.endsWith("PreBuild")
        || (name.contains("Merge") && name.contains("Resources"))
        || (name.startsWith("map") && name.contains("SourceSet"))
        || (name.startsWith("package") && name.endsWith("Resources"))
        || (name.startsWith("generate") && name.endsWith("RFile"))) {
        dependsOn(syncHebrewIwResources)
    }
}

android {
    namespace = "com.overdrive.glasskit"
    compileSdk = 36

    defaultConfig {
        minSdk = 28
    }

    sourceSets {
        getByName("main") {
            res.srcDir(hebrewIwResDir)
        }
    }

    lint {
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
}

dependencies {
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.junit)
}
