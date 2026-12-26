plugins {
    id("com.android.library") version "8.7.3" apply false
}

val moduleVersionName = "1.0.0"
val moduleVersionCode = 100

extra["moduleVersionName"] = moduleVersionName
extra["moduleVersionCode"] = moduleVersionCode

if (findProject(":dex-payload") != null && findProject(":native-zygisk") != null) {
    tasks.register<Zip>("packageZygiskModule") {
        group = "distribution"
        description = "Packages the ReSukiSU / NeoZygisk arm64-v8a module zip."

        dependsOn(":common:test", ":native-zygisk:assembleRelease", ":dex-payload:buildModDex")

        archiveFileName.set("fb-clean-zygisk-arm64.zip")
        destinationDirectory.set(layout.buildDirectory.dir("distributions"))

        // Module metadata and ReSukiSU / KernelSU / Magisk installer scripts
        from(layout.projectDirectory.dir("module")) {
            include("module.prop", "customize.sh", "META-INF/**")
        }

        // Single self-contained arm64-v8a Zygisk shared library extracted from release AAR
        from(zipTree(project(":native-zygisk").layout.buildDirectory.file("outputs/aar/native-zygisk-release.aar"))) {
            include("jni/arm64-v8a/libfbclean_zygisk.so")
            eachFile {
                path = "zygisk/arm64-v8a.so"
            }
            includeEmptyDirs = false
        }

        // Pure-Java mod.dex loaded via InMemoryDexClassLoader
        from(project(":dex-payload").layout.buildDirectory.dir("mod-dex")) {
            include("mod.dex")
            into("assets")
        }
    }
}
