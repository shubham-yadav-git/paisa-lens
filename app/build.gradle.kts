import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.shubhamy.paisalens"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.shubhamy.paisalens"
        minSdk = 26
        targetSdk = 37
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "1.0.0"
    }

    // Release signing: CI env vars, or keystore.properties locally (git-ignored).
    val localSigning = Properties().apply {
        rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
    }
    fun signingValue(env: String, prop: String): String? = System.getenv(env) ?: localSigning.getProperty(prop)
    val storePath = signingValue("KEYSTORE_FILE", "storeFile")

    signingConfigs {
        if (storePath != null) {
            create("release") {
                storeFile = rootProject.file(storePath)
                storePassword = signingValue("KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // FLAG_SECURE off in debug so screenshots for the store can be captured.
            buildConfigField("boolean", "SECURE_SCREENS", "false")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
            buildConfigField("boolean", "SECURE_SCREENS", "true")
            // Phones are ARM. x86 copies of SQLCipher (~2.2 MB) only serve emulators and
            // Intel Chromebooks; debug builds keep them for the x86 emulator.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        // PdfBox logs through android.util.Log; in JVM unit tests those calls just return.
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        resources {
            // BouncyCastle (pulled in by pdfbox-android for certificate-locked PDFs) ships
            // ~4 MB of post-quantum algorithm data. PdfBox never references it.
            excludes += "org/bouncycastle/pqc/**"
        }
    }
        buildFeatures {
        compose = true
        buildConfig = true
    }
}

// testdata/merchant-aliases.json (shared with iOS) is the only copy: each variant gets it as a generated asset.
abstract class CopyMerchantAliases : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val source: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        source.get().asFile.copyTo(outputDir.get().file("merchant-aliases.json").asFile, overwrite = true)
    }
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val copy = tasks.register<CopyMerchantAliases>("copy${name}MerchantAliases") {
            source.set(rootProject.file("testdata/merchant-aliases.json"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copy, CopyMerchantAliases::outputDir)
    }
}

// MerchantAliasesAssetTest checks the merged debug assets against testdata.
tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }.configureEach {
    dependsOn("mergeDebugAssets")
    val merged = layout.buildDirectory.dir("intermediates/assets/debug/mergeDebugAssets")
    inputs.dir(merged)
    systemProperty("mergedAssets", merged.get().asFile.path)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.sqlite)
    implementation(libs.sqlcipher.android)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.pdfbox.android)
    // On-device AI (Gemini Nano through AICore, a separate system app). Its network permissions are stripped in the manifest.
    implementation(libs.mlkit.genai.prompt)
    // "Check for updates": asks the Play Store app over IPC. Adds no permissions.
    implementation(libs.play.app.update)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.org.json) // real org.json for the shared SMS corpus (android.jar only has stubs)
    testImplementation(libs.sqlite.jdbc) // runs the Room migration SQL against real SQLite on the JVM
}

// Unit tests run PdfBox on the JVM, where Android assets don't exist. PdfBox then looks for its
// bundled font metrics on the classpath, so put the AAR's assets there (tests only).
val pdfboxTestResources = tasks.register<Jar>("pdfboxTestResources") {
    val aar = configurations.detachedConfiguration(
        dependencies.create(libs.pdfbox.android.get().let { "${it.group}:${it.name}:${it.version}@aar" })
    ).apply { isTransitive = false }
    from(zipTree(aar.singleFile)) {
        include("assets/**")
        eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
        includeEmptyDirs = false
    }
    archiveFileName.set("pdfbox-test-resources.jar")
    destinationDirectory.set(layout.buildDirectory.dir("pdfbox-test-resources"))
}
dependencies {
    testImplementation(files(pdfboxTestResources))
}
