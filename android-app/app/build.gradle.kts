plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

// Build flags (all optional):
//   -Pabi=arm64-v8a|x86_64   only package one ABI (phone: arm64-v8a, emulator: x86_64)
//   -Pbackend=fake|real      default printer backend on first launch (runtime toggle overrides)
//   -PappId=<id>             override applicationId (docs/USAGE.md)
//   -PbuildPython=<path>     Python 3.13 interpreter used at build time (default: python3.13 on PATH)
//   -PklipperDir=<path>      a Klipper checkout: bundles klippy and its NDK-built C helper, enabling the Klipper
//                            backend (docs/KLIPPER.md). Without it the app builds exactly as before and a board
//                            that reports Klipper gets a clear "not built in" refusal.
//   -PklipperSimDict=<path>  a klipper.dict (Klipper built with test/configs/linuxprocess.config) for the
//                            sim-klipper test backend
val onlyAbi = project.findProperty("abi") as String?
val defaultBackend = (project.findProperty("backend") as String?) ?: "fake"
val appIdOverride = project.findProperty("appId") as String?
val klipperDir: File? = (project.findProperty("klipperDir") as String?)?.let { File(it).absoluteFile }
    ?.also { require(File(it, "klippy/klippy.py").isFile) { "-PklipperDir=$it is not a Klipper checkout (no klippy/klippy.py)" } }
val klipperSimDict: File? = (project.findProperty("klipperSimDict") as String?)?.let { File(it).absoluteFile }
    ?.also { require(it.isFile) { "-PklipperSimDict=$it not found" } }

// Git commit and dirty flag, reported by the MCP server_info tool. "unknown" when git is not available.
fun git(vararg args: String): String? = try {
    val p = ProcessBuilder(listOf("git") + args).directory(rootDir).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText().trim()
    if (p.waitFor() == 0) out else null
} catch (e: Exception) { null }
val gitCommit = git("rev-parse", "--short=10", "HEAD") ?: "unknown"
val gitDirty = git("status", "--porcelain")?.isNotEmpty() ?: false

android {
    namespace = "com.javcabr.printerbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = appIdOverride ?: "com.javcabr.printerbridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "DEFAULT_BACKEND", "\"$defaultBackend\"")
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
        buildConfigField("boolean", "GIT_DIRTY", "$gitDirty")
        buildConfigField("boolean", "KLIPPER", "${klipperDir != null}")
        ndk {
            abiFilters += if (onlyAbi != null) listOf(onlyAbi) else listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "META-INF/*" }

    if (klipperDir != null) {
        // klippy's C helper (stepper pulse compression, kinematics, the serial queue), built with the NDK
        // instead of by gcc at run time. Only the NDK itself is needed (ndk-build), not CMake.
        ndkVersion = "27.2.12479018"
        externalNativeBuild { ndkBuild { path = file("src/klipper/Android.mk") } }
        defaultConfig.externalNativeBuild { ndkBuild { arguments("KLIPPER_DIR=$klipperDir") } }
    }
}

// klippy's Python sources go into the APK as assets (klippy wants real files, so KlipperPaths extracts them).
// Generated here rather than checked in: Klipper is GPLv3 and stays out of this repository.
val klipperAssets = layout.buildDirectory.dir("generated/klipperAssets")
if (klipperDir != null) {
    val stageKlipper = tasks.register<Copy>("stageKlipper") {
        from(File(klipperDir, "klippy")) {
            include("**/*.py", "**/*.cfg")
            exclude("chelper/**")
            into("klipper/klippy")
        }
        from(File(klipperDir, "klippy/chelper/__init__.py")) { into("klipper/klippy/chelper") }
        klipperSimDict?.let { d -> from(d) { rename { "sim.dict" }; into("klipper") } }
        val rev = git("-C", klipperDir.path, "rev-parse", "--short=10", "HEAD") ?: "unknown"
        doLast { File(klipperAssets.get().asFile, "klipper/VERSION").writeText(rev) }
        into(klipperAssets)
    }
    android.sourceSets["main"].assets.srcDir(klipperAssets)
    tasks.matching { it.name.matches(Regex("merge.*Assets")) }.configureEach { dependsOn(stageKlipper) }
}

// Embedded Python version. 3.13 (not 3.14) because Chaquopy's package index only has Android
// builds of some native packages (e.g. `cryptography`) up to cp313.
val pythonVersion = "3.13"

// Build-time interpreter: must have the SAME major.minor as `pythonVersion` (Chaquopy uses it
// to compile .py -> .pyc). Override with -PbuildPython=/path/to/python3.13; default: `python3.13`
// on PATH (e.g. installed with `uv python install 3.13`).
val buildPythonCmd: String = (project.findProperty("buildPython") as String?) ?: "python$pythonVersion"
fun resolveOnPath(cmd: String): File? {
    if (cmd.contains(File.separatorChar)) return File(cmd).takeIf { it.canExecute() }
    return System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
        .map { File(it, cmd) }.firstOrNull { it.isFile && it.canExecute() }
}
val buildPythonExe: File = resolveOnPath(buildPythonCmd) ?: throw GradleException(
    "Python $pythonVersion build interpreter '$buildPythonCmd' not found. Install Python $pythonVersion " +
    "(for example `uv python install $pythonVersion`, which puts python$pythonVersion in ~/.local/bin) " +
    "or pass -PbuildPython=/path/to/python$pythonVersion.")

// One source for the CH340 driver: legacy/ch340_serial.py at the repository root (the old command-line scripts import it).
// Every build copies it over app/src/main/python/ch340_serial.py (git-ignored), so the app can never embed a stale or edited copy.
val syncCh340 = tasks.register<Copy>("syncCh340") {
    val source = rootDir.resolve("../legacy/ch340_serial.py")
    from(source)
    into(file("src/main/python"))
    doFirst { require(source.isFile) { "legacy/ch340_serial.py (the one source of the CH340 driver) not found next to android-app/" } }
}
tasks.named("preBuild") { dependsOn(syncCh340) }
// Chaquopy's source-merge tasks read src/main/python: they must run after the copy (Gradle refuses an undeclared dependency)
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("PythonSources") }.configureEach { dependsOn(syncCh340) }

chaquopy {
    defaultConfig {
        version = pythonVersion
        buildPython(buildPythonExe.absolutePath)
        pip {
            // TLS (self-signed cert, PKCS12). 42.0.8 is the newest Android cp313 build on Chaquopy's index.
            install("cryptography==42.0.8")
            // ACME client (certbot's library). acme/certbot 4+ need cryptography >= 43; these are the
            // newest versions compatible with 42.0.8.
            install("acme==3.1.0")
            install("josepy==1.15.0")
            if (klipperDir != null) {
                // klippy-requirements.txt, at the versions Chaquopy has Android cp313 wheels for.
                // python-can (CAN-bus MCUs) and msgspec (optional) are not needed.
                install("greenlet==3.1.1")
                install("cffi==1.17.1")
                install("jinja2")
                install("markupsafe")
                install("pyserial")
            }
        }
    }
}

dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}
