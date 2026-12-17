// Stand-ins for the two androidx.test classes the on-device tests use, so they can be type-checked here.
package androidx.test.ext.junit.runners
class AndroidJUnit4(k: Class<*>) : org.junit.runners.BlockJUnit4ClassRunner(k)
