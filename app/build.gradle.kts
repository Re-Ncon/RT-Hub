import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.rtwp.hub"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.rtwp.hub"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
        buildConfigField("String", "GITHUB_REPO", "\"${property("rthub.repo")}\"")
    }

    signingConfigs {
        create("release") {
            val ks = localProps.getProperty("HUB_KEYSTORE")
            if (ks != null && rootProject.file(ks).exists()) {
                storeFile = rootProject.file(ks)
                storePassword = localProps.getProperty("HUB_KEYSTORE_PASSWORD")
                keyAlias = localProps.getProperty("HUB_KEY_ALIAS")
                keyPassword = localProps.getProperty("HUB_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val rel = signingConfigs.getByName("release")
            signingConfig = if (rel.storeFile != null) rel else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("native/libs"))
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
}

/*
 * Нативные библиотеки (ByeDPI, hev-socks5-tunnel) собираем ndk-build'ом сами:
 * make из NDK ломается на кириллице в пути проекта ("Разработки"), поэтому исходники
 * копируются во временную папку с латинским путём, а готовые .so — в build/native/libs.
 */
val buildNative by tasks.registering {
    val jniDir = file("src/main/jni")
    val outLibs = layout.buildDirectory.dir("native/libs")
    inputs.dir(jniDir)
    outputs.dir(outLibs)
    doLast {
        val sdkDir = localProps.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME")
            ?: error("Не найден Android SDK (sdk.dir в local.properties)")
        val ndkDir = File(sdkDir, "ndk/${android.ndkVersion}")
        val ndkBuild = File(ndkDir, if (System.getProperty("os.name").startsWith("Windows")) "ndk-build.cmd" else "ndk-build")
        val work = File(System.getProperty("java.io.tmpdir"), "rthub-native")
        val src = File(work, "jni")
        src.deleteRecursively()
        jniDir.copyRecursively(src, overwrite = true)
        val libs = File(work, "libs")
        libs.deleteRecursively()
        val proc = ProcessBuilder(
            ndkBuild.absolutePath,
            "NDK_PROJECT_PATH=null",
            "APP_BUILD_SCRIPT=" + File(src, "Android.mk").absolutePath,
            "NDK_APPLICATION_MK=" + File(src, "Application.mk").absolutePath,
            "NDK_OUT=" + File(work, "obj").absolutePath,
            "NDK_LIBS_OUT=" + libs.absolutePath,
            "-j" + Runtime.getRuntime().availableProcessors(),
        ).directory(work).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        if (proc.waitFor() != 0) {
            println(log)
            error("ndk-build завершился с ошибкой")
        }
        val out = outLibs.get().asFile
        out.deleteRecursively()
        libs.walkTopDown().filter { it.isFile && it.name.endsWith(".so") }.forEach {
            it.copyTo(File(out, it.relativeTo(libs).path), overwrite = true)
        }
    }
}
tasks.named("preBuild") { dependsOn(buildNative) }
