plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

val onlyAbi = project.findProperty("abi") as String?
val buildPythonCmd: String = (project.findProperty("buildPython") as String?) ?: "python3.13"
val buildPythonExe = System.getenv("PATH").split(File.pathSeparator)
    .map { File(it, buildPythonCmd) }.firstOrNull { it.canExecute() }
    ?: throw GradleException("Python 3.13 build interpreter '$buildPythonCmd' not found (-PbuildPython=...)")

android {
    namespace = "com.javcabr.klipperspike"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.javcabr.klipperspike"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += if (onlyAbi != null) listOf(onlyAbi) else listOf("arm64-v8a", "x86_64") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "META-INF/*" }
}

chaquopy {
    defaultConfig {
        version = "3.13"
        buildPython(buildPythonExe.absolutePath)
        pip {
            // klippy-requirements.txt, with the versions Chaquopy has Android cp313 wheels for.
            // python-can (CAN bus MCUs only) and msgspec (optional) are left out on purpose.
            install("greenlet==3.1.1")
            install("cffi==1.17.1")
            install("jinja2")
            install("markupsafe")
            install("pyserial")
        }
    }
}
