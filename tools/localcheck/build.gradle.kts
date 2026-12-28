plugins { kotlin("jvm") version "2.3.10" }
kotlin { jvmToolchain(21) }
val app = rootDir.resolve("../../app/src")
sourceSets {
    main { kotlin.srcDir(app.resolve("main/java/com/tjshea/vault/core")) }
    test { kotlin.srcDir(app.resolve("test/java")) }
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.crypto.tink:tink:1.18.0")
    testImplementation("org.bouncycastle:bcprov-jdk18on:1.82")
}
tasks.test {
    maxParallelForks = 4
    maxHeapSize = "1g"
    for (p in listOf("vault.fuzz", "vault.fuzzFrom")) System.getProperty(p)?.let { systemProperty(p, it) }
    systemProperty("vault.fixtureDir", layout.buildDirectory.dir("fixture").get().asFile.path)
}
