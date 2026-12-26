import java.io.File

plugins {
    id("com.android.library")
}

android {
    namespace = "id.fbclean.payload"
    compileSdk = 35

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = false
        resValues = false
    }
}

dependencies {
    implementation(project(":common"))
}

tasks.register<Exec>("buildModDex") {
    group = "build"
    description = "Compiles Pure-Java :dex-payload + :common classes into a standalone assets/mod.dex via d8."

    dependsOn("bundleReleaseClassesToCompileJar", ":common:jar")

    val outDir = layout.buildDirectory.dir("mod-dex")
    outputs.dir(outDir)

    doFirst {
        val outDirFile = outDir.get().asFile
        outDirFile.mkdirs()

        val sdkDir = android.sdkDirectory
        val buildToolsDir = File(sdkDir, "build-tools/${android.buildToolsVersion}")
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val d8Bin = File(buildToolsDir, if (isWin) "d8.bat" else "d8")
        require(d8Bin.exists()) { "d8 binary not found at ${d8Bin.absolutePath}" }

        val androidJar = File(sdkDir, "platforms/android-${android.compileSdk}/android.jar")
        val payloadClassesJar = fileTree(layout.buildDirectory.dir("intermediates/compile_library_classes_jar/release")) {
            include("**/*.jar")
        }.singleFile
        val commonJar = project(":common").layout.buildDirectory.file("libs/common.jar").get().asFile

        commandLine(
            d8Bin.absolutePath,
            "--release",
            "--min-api", "33",
            "--lib", androidJar.absolutePath,
            "--output", outDirFile.absolutePath,
            payloadClassesJar.absolutePath,
            commonJar.absolutePath
        )
    }

    doLast {
        val outDirFile = outDir.get().asFile
        val classesDex = File(outDirFile, "classes.dex")
        val modDex = File(outDirFile, "mod.dex")
        require(classesDex.exists()) { "d8 did not produce classes.dex in ${outDirFile.absolutePath}" }
        if (modDex.exists()) modDex.delete()
        check(classesDex.renameTo(modDex)) { "Failed to rename classes.dex to mod.dex" }
        println("[dex-payload] Generated ${modDex.absolutePath} (${modDex.length()} bytes)")
    }
}
