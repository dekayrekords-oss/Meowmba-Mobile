plugins {
    alias(libs.plugins.android.library)
    id("com.chaquo.python") version "17.2.0"
}

val existingWorkspace = rootProject.file("../../fold-offline-app-builder-20261205")
val compilerDirectory = rootProject.file(
    providers.gradleProperty("meowNativeCompilerDir").getOrElse("../validation/native-compiler-probe")
)
// The batch compiler needs to run on ART, which has no javax.lang.model.SourceVersion.
val eclipseCompiler = compilerDirectory.resolve("ecj-4.12.jar")
val compileApi = compilerDirectory.resolve("meow-compile-api-36.jar")
val dexCompiler = androidComponents.sdkComponents.sdkDirectory.map { it.file("build-tools/37.0.0/lib/d8.jar") }
val workspaceAssets = layout.buildDirectory.dir("workspace-assets")
val workspacePython = layout.buildDirectory.dir("workspace-python")
val stageWorkspacePython by tasks.registering(Sync::class) {
    from(existingWorkspace) { include("builder.py", "canvas_appearance.py", "coding_workspace.py", "creation.py", "native_code.py") }
    into(workspacePython)
}
val stageWorkspaceAssets by tasks.registering(Sync::class) {
    dependsOn(":coding-shell:assembleRelease")
    doFirst {
        check(eclipseCompiler.isFile && compileApi.isFile && dexCompiler.get().asFile.isFile) {
            "The offline Java compiler inputs are missing. Check meowNativeCompilerDir and Android Build Tools 37.0.0."
        }
    }
    into(workspaceAssets)
    into("meow_workspace") {
        from(existingWorkspace) { include("workspace.html", "workspace.css", "workspace.js") }
        from(project(":coding-shell").layout.buildDirectory.file(
            "outputs/apk/release/coding-shell-release-unsigned.apk"
        )) { rename { "template.apk" } }
        from(compileApi) { rename { "native-api.jar" } }
        into("licenses") {
            from(zipTree(eclipseCompiler)) { include("about.html"); rename { "eclipse-compiler.html" } }
            from(dexCompiler.map { zipTree(it.asFile) }) { include("LICENSE"); rename { "d8.txt" } }
        }
    }
}

android {
    namespace = "com.meow.projects.runtime"
    compileSdk = 36
    defaultConfig {
        minSdk = 31
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

androidComponents.onVariants { variant ->
    val taskVariant = variant.name.replaceFirstChar(Char::uppercaseChar)
    variant.sources.assets?.addStaticSourceDirectory(workspaceAssets.get().asFile.absolutePath)
    tasks.matching { it.name == "merge${taskVariant}Assets" }.configureEach {
        dependsOn(stageWorkspaceAssets)
    }
    tasks.matching { it.name == "merge${taskVariant}PythonSources" }.configureEach {
        dependsOn(stageWorkspacePython)
    }
}

chaquopy {
    defaultConfig {
        version = "3.12"
        buildPython(providers.gradleProperty("meowCodingPython").getOrElse("python3.12"))
    }
    sourceSets.getByName("main").srcDir(workspacePython.get().asFile)
}

dependencies {
    implementation("com.android.tools.build:apksig:${libs.versions.agp.get()}")
    implementation(files(eclipseCompiler, dexCompiler))
}
