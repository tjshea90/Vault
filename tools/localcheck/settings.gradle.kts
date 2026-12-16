// Local, SDK-free check (the cloud container has no Android SDK): compiles and tests the plain-Kotlin core,
// and type-checks the Android code against Robolectric's android-all jar with a generated R stub.
// Run: gradle -p tools/localcheck test androidCheck --offline? (first run needs Maven Central)
pluginManagement { repositories { mavenCentral() } }
dependencyResolutionManagement { repositories { mavenCentral() } }
rootProject.name = "vault-localcheck"
