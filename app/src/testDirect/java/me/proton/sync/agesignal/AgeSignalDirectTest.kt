package me.proton.sync.agesignal

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertTrue
import org.junit.Test

/** The direct version asks nobody for an age signal (2.2.10, B-002): registering it does nothing at all. */
class AgeSignalDirectTest {

    /** An app that fails the test at whatever a check would need of it. */
    private class Untouchable : Application() {
        private fun touched(): Nothing = throw AssertionError("the direct version did something for the age signal")
        override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) = touched()
        override fun getApplicationContext(): Context = touched()
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = touched()
        override fun getPackageManager() = touched()
    }

    @Test
    fun `registering the direct version touches nothing`() {
        val direct: AgeSignalRequester = AgeSignal
        direct.register(Untouchable())
    }

    @Test
    fun `the direct build has no class of Google's age signals library`() {
        for (name in listOf(
            "com.google.android.play.agesignals.AgeSignalsManager",
            "com.google.android.play.core.common.PlayCoreDialogWrapperActivity",
            "com.google.android.gms.tasks.Task",
        )) {
            val there = try {
                Class.forName(name, false, javaClass.classLoader)
                true
            } catch (_: ClassNotFoundException) {
                false
            }
            assertTrue("$name is in the direct build", !there)
        }
    }
}
