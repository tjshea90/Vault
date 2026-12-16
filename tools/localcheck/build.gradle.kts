plugins { kotlin("jvm") version "2.3.10" }
kotlin { jvmToolchain(21) }
val app = rootDir.resolve("../../app/src")
sourceSets {
    main { kotlin.srcDir(app.resolve("main/java/com/tjshea/vault/core")) }
    test { kotlin.srcDir(app.resolve("test/java")) }
}
dependencies { testImplementation("junit:junit:4.13.2") }
tasks.test { systemProperty("vault.fixtureDir", layout.buildDirectory.dir("fixture").get().asFile.path) }
