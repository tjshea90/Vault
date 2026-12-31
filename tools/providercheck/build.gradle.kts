// The real VaultProvider.kt, Edits.kt and core on the JVM (stand-ins of tools/editcheck and a few more). Made by the third reviewer of 1.4.0.
//   gradle test --tests '*ProviderTest*'       with a clock turned by the test
//   bash threads.sh NAME FROM COUNT            rounds of 3 s with real threads: apps that save, read and ask, Tj who locks, renames and moves
plugins { kotlin("jvm") version "2.3.10" }
kotlin { jvmToolchain(21) }
val app = rootDir.resolve("../../app/src/main/java/com/tjshea/vault")
val ed = rootDir.resolve("../editcheck/src/stubs")
sourceSets {
    main { kotlin.srcDir(app.resolve("core")).exclude("SaveBox.kt"); kotlin.srcDir(layout.buildDirectory.dir("stubs")); kotlin.srcDir("src/stubs"); kotlin.srcDir(layout.buildDirectory.dir("edits")) }
    test { kotlin.srcDir("src/test") }
}
val takeEdits by tasks.registering(Sync::class) {
    from(app) { include("Edits.kt", "VaultProvider.kt") }
    from(app.resolve("core")) { include("SaveBox.kt"); rename { "SaveBoxSteps.kt" }; filter { it.replace(".renameTo(", ".stepRenameTo(").replace(".delete()", ".stepDelete()").replace("FileOutputStream(tmp).use {", "stepWrite(tmp).use {") } }
    into(layout.buildDirectory.dir("edits"))
}
// -Dprov.fast=1: the waiting times of Edits.kt a hundred times shorter, for the test with real threads
val fast = System.getProperty("prov.fast") != null
takeEdits { if (fast) filter { it.replace("IDLE_MS = 5_000L", "IDLE_MS = 80L").replace("QUICK_MS = 300L", "QUICK_MS = 15L").replace("DEAD_MS = 500L", "DEAD_MS = 25L").replace("RETRY_MS = 30_000L", "RETRY_MS = 300L") }; inputs.property("fast", fast) }
val takeStubs by tasks.registering(Sync::class) { from(ed) { exclude("Android.kt", "System.kt") }; into(layout.buildDirectory.dir("stubs")) }
tasks.named("compileKotlin") { dependsOn(takeEdits, takeStubs) }
dependencies { testImplementation("junit:junit:4.13.2") }
tasks.register("printClasspath") { val c = sourceSets["test"].runtimeClasspath; doLast { println(c.asPath) } }
tasks.test {
    jvmArgs("--add-opens", "java.base/java.io=ALL-UNNAMED")
    testLogging { showStandardStreams = true; events("passed", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT }
    outputs.upToDateWhen { false }
    for (p in System.getProperties().stringPropertyNames()) if (p.startsWith("prov.")) systemProperty(p, System.getProperty(p))
}
