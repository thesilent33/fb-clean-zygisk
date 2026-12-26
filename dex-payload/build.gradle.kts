import java.io.File
import java.util.zip.ZipFile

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

    dependsOn("assembleRelease", ":common:jar")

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
        val aarFile = layout.buildDirectory.file("outputs/aar/dex-payload-release.aar").get().asFile
        require(aarFile.exists()) { "Release AAR not found at ${aarFile.absolutePath}" }

        val extractedJar = File(outDirFile, "payload-classes.jar")
        ZipFile(aarFile).use { zip ->
            val entry = zip.getEntry("classes.jar")
                ?: error("classes.jar missing inside ${aarFile.absolutePath}")
            zip.getInputStream(entry).use { input ->
                extractedJar.outputStream().use { output -> input.copyTo(output) }
            }
        }

        val commonJar = project(":common").layout.buildDirectory.file("libs/common.jar").get().asFile
        require(commonJar.exists()) { "common.jar not found at ${commonJar.absolutePath}" }

        commandLine(
            d8Bin.absolutePath,
            "--release",
            "--min-api", "33",
            "--lib", androidJar.absolutePath,
            "--output", outDirFile.absolutePath,
            extractedJar.absolutePath,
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
        File(outDirFile, "payload-classes.jar").delete()
        println("[dex-payload] Generated ${modDex.absolutePath} (${modDex.length()} bytes)")
    }
}
