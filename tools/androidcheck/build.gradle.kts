// Type-checks the app's Android code against the real Android 16 API (Robolectric's android-all jar),
// without the Android SDK. CI does the real build; this only catches mistakes early.
plugins { kotlin("jvm") version "2.3.10" }
repositories { mavenCentral() }
kotlin { jvmToolchain(21) }
val app = rootDir.resolve("../../app/src/main")
sourceSets["main"].kotlin.srcDirs(app.resolve("java"), layout.buildDirectory.dir("gen"))
dependencies { compileOnly("org.robolectric:android-all:16-robolectric-13921718") }
val genR by tasks.registering(Exec::class) {
    commandLine("python3", "gen_r.py", app.resolve("res").path, layout.buildDirectory.file("gen/R.kt").get().asFile.path)
    doFirst { layout.buildDirectory.dir("gen").get().asFile.mkdirs() }
}
tasks.named("compileKotlin") { dependsOn(genR) }
