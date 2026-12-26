package id.harness.hcbridge

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import android.net.Uri
import android.view.View
import com.google.android.material.chip.ChipGroup
import com.google.android.material.chip.Chip
import com.google.android.material.navigation.NavigationBarView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BackupRecreationTest {
    @Test fun cancellingPendingRequestsWipesBothPasswords() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val state = ViewModelProvider(activity)[BackupPasswords::class.java]
                val export = "synthetic-export".toCharArray()
                val importPassword = "synthetic-import".toCharArray()
                state.put(true, export)
                state.put(false, importPassword)
                state.cancel(true)
                state.cancel(false)
                assertTrue(export.all { it == '\u0000' })
                assertTrue(importPassword.all { it == '\u0000' })
                assertNull(state.take(true))
                assertNull(state.take(false))
            }
        }
    }

    @Test fun importInProgressSurvivesRecreationAndRefreshesCurrentSettings() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(ctx.cacheDir, "rotation-${System.nanoTime()}.hcbak")
        val uri = Uri.fromFile(file)
        val password = "synthetic-rotation-only".toCharArray()
        Prefs.setInterval(ctx, 120)
        Backup.exportTo(ctx, uri, password, "")
        Prefs.setInterval(ctx, 30)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var state: BackupPasswords? = null
        try {
            // Deterministically hold the real import at its IO boundary during recreation.
            synchronized(Backup) {
                scenario.onActivity { activity ->
                    activity.findViewById<NavigationBarView>(R.id.nav).selectedItemId = R.id.nav_settings
                    state = ViewModelProvider(activity)[BackupPasswords::class.java]
                    state!!.put(false, password)
                    assertTrue(state!!.start(ctx, false, uri))
                    assertTrue(state!!.busy.value == true)
                    assertFalse(activity.findViewById<View>(R.id.btnBackupExport).isEnabled)
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertSame(state, ViewModelProvider(activity)[BackupPasswords::class.java])
                    assertTrue(state!!.busy.value == true)
                    assertFalse(activity.findViewById<View>(R.id.btnBackupImport).isEnabled)
                    val rejected = "synthetic-duplicate".toCharArray()
                    assertFalse(state!!.put(true, rejected))
                    assertTrue(rejected.all { it == '\u0000' })
                }
            }
            val deadline = System.currentTimeMillis() + 20_000
            var refreshed = false
            while (System.currentTimeMillis() < deadline && !refreshed) {
                scenario.onActivity { activity ->
                    val group = activity.findViewById<ChipGroup>(R.id.intervalGroup)
                    val selected = group.findViewById<Chip>(group.checkedChipId)
                    refreshed = Prefs.interval(ctx) == 120 && state!!.busy.value == false &&
                        selected?.text?.toString()?.contains("120") == true &&
                        activity.findViewById<NavigationBarView>(R.id.nav).selectedItemId == R.id.nav_settings &&
                        activity.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.topBar).title ==
                            activity.getString(R.string.nav_settings)
                }
                if (!refreshed) Thread.sleep(100)
            }
            assertTrue("The current Activity must reflect the completed import", refreshed)
            assertTrue(password.all { it == '\u0000' })
        } finally {
            scenario.close()
            password.fill('\u0000')
            file.delete()
        }
    }

    @Test fun pendingPasswordAndSettingsPageSurviveRecreationAndFinalCloseWipesPasswords() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val export = "synthetic-export-password".toCharArray()
        val importPassword = "synthetic-import-password".toCharArray()
        var original: BackupPasswords? = null
        scenario.onActivity { activity ->
            activity.findViewById<NavigationBarView>(R.id.nav).selectedItemId = R.id.nav_settings
            original = ViewModelProvider(activity)[BackupPasswords::class.java]
            original!!.put(true, export)
            original!!.put(false, importPassword)
        }
        scenario.recreate()
        scenario.onActivity { activity ->
            val retained = ViewModelProvider(activity)[BackupPasswords::class.java]
            assertSame(original, retained)
            assertTrue(export.any { it != '\u0000' })
            assertEquals(R.id.nav_settings, activity.findViewById<NavigationBarView>(R.id.nav).selectedItemId)
            assertEquals(activity.getString(R.string.nav_settings),
                activity.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.topBar).title)
        }
        scenario.close()
        assertTrue(export.all { it == '\u0000' })
        assertTrue(importPassword.all { it == '\u0000' })
    }

    @Test fun replacingPendingPasswordWipesThePreviousArrayAndTakeIsSingleUse() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val passwords = ViewModelProvider(activity)[BackupPasswords::class.java]
                val previous = "synthetic-previous-password".toCharArray()
                val next = "synthetic-next-password".toCharArray()
                passwords.put(true, previous)
                passwords.put(true, next)
                assertTrue(previous.all { it == '\u0000' })
                assertSame(next, passwords.take(true))
                assertNull(passwords.take(true))
                next.fill('\u0000')
            }
        }
    }
}
