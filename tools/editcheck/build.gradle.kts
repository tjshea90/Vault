// The real Edits.kt and the real core on the JVM, with small stand-ins for the Android classes it uses (real files under /proc/self/fd, a
// clock and a message queue the test turns by hand): what becomes of files other apps change, in every order of things that can happen.
// Made by the reviewer of 1.4.0. Run it with `gradle test`; more random orders with
//   bash random.sh 1000        (a thousand of each kind, side by side; -Dedit.loud=1 tells every step)
// or one of them: bash random.sh 1 SEED [-Dedit.kills=1] [-Dedit.full=1] -Dedit.loud=1
// edit.kills: Vault's process is killed at random steps on the disk; edit.full: the disk is full now and then.
plugins { kotlin("jvm") version "2.3.10" }
kotlin { jvmToolchain(21) }
val app = rootDir.resolve("../../app/src/main/java/com/tjshea/vault")
sourceSets {
    main { kotlin.srcDir(app.resolve("core")).exclude("SaveBox.kt"); kotlin.srcDir("src/stubs"); kotlin.srcDir(layout.buildDirectory.dir("edits")) }
    test { kotlin.srcDir("src/test") }
}
val takeEdits by tasks.registering(Copy::class) {
    from(app) { include("Edits.kt") }
    // The same code; each of its steps on the disk is told to the test first and afterwards.
    from(app.resolve("core")) { include("SaveBox.kt"); rename { "SaveBoxSteps.kt" }; filter { it.replace(".renameTo(", ".stepRenameTo(").replace(".delete()", ".stepDelete()").replace("FileOutputStream(tmp).use {", "stepWrite(tmp).use {") } }
    into(layout.buildDirectory.dir("edits"))
}
tasks.named("compileKotlin") { dependsOn(takeEdits) }
dependencies { testImplementation("junit:junit:4.13.2") }
tasks.register("printClasspath") { val c = sourceSets["test"].runtimeClasspath; doLast { println(c.asPath) } }
tasks.test {
    jvmArgs("--add-opens", "java.base/java.io=ALL-UNNAMED")
    testLogging { showStandardStreams = true; events("passed", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT }
    outputs.upToDateWhen { false }
    for (p in listOf("from", "count", "loud", "addr", "kills", "where", "still", "full", "notes")) System.getProperty("edit.$p")?.let { systemProperty("edit.$p", it) }
}
