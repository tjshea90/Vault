// Reviewer's harness: the real Edits.kt and the real core on the JVM, with small stand-ins for the Android classes it uses
// (real files under /proc/self/fd, a clock and a message queue the test turns by hand).
plugins { kotlin("jvm") version "2.3.10" }
kotlin { jvmToolchain(21) }
/** -Porig: the code as it was handed over; without: with the fixes tried in this copy. */
val orig = providers.gradleProperty("orig").isPresent
val app = rootDir.resolve(if (orig) "orig/app/src/main/java/com/tjshea/vault" else "../../app/src/main/java/com/tjshea/vault")
sourceSets {
    main { kotlin.srcDir(app.resolve("core")).exclude("SaveBox.kt"); kotlin.srcDir("src/stubs"); if (orig) kotlin.srcDir("src/shim"); kotlin.srcDir(layout.buildDirectory.dir(if (orig) "edits-orig" else "edits")) }
    test { kotlin.srcDir("src/test") }
}
val takeEdits by tasks.registering(Copy::class) {
    from(app) { include("Edits.kt") }
    // The same code; each of its steps on the disk is told to the test first and afterwards.
    from(app.resolve("core")) { include("SaveBox.kt"); rename { "SaveBoxSteps.kt" }; filter { it.replace(".renameTo(", ".stepRenameTo(").replace(".delete()", ".stepDelete()").replace("FileOutputStream(tmp).use {", "stepWrite(tmp).use {") } }
    into(layout.buildDirectory.dir(if (orig) "edits-orig" else "edits"))
}
tasks.named("compileKotlin") { dependsOn(takeEdits) }
dependencies { testImplementation("junit:junit:4.13.2") }
tasks.test {
    jvmArgs("--add-opens", "java.base/java.io=ALL-UNNAMED")
    testLogging { showStandardStreams = true; events("passed", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT }
    outputs.upToDateWhen { false }
    for (p in listOf("rev.from", "rev.count", "rev.loud", "rev.addr", "rev.kills", "rev.where", "rev.still", "rev.full")) System.getProperty(p)?.let { systemProperty(p, it) }
}
