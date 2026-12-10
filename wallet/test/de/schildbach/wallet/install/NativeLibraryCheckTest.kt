/*
 * Copyright 2026 Dash Core Group.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.install

import de.schildbach.wallet.install.NativeLibraryCheck.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLibraryCheckTest {

    private val abiDir = "/data/app/x/base.apk!/lib/arm64-v8a"

    /** A class loader lookup that finds exactly [present]. */
    private fun check(present: Collection<String>): State =
        NativeLibraryCheck.inspect { name -> if (name in present) "$abiDir/lib$name.so" else null }

    @Test
    fun everyLibraryFound_isPresent() {
        assertEquals(State.PRESENT, check(NativeLibraryCheck.REQUIRED_LIBRARIES))
    }

    // The 12.0.2 crash: the base APK of a bundle installed without its config.<abi> split.
    @Test
    fun noLibraryFound_isMissing() {
        assertEquals(State.MISSING, check(emptyList()))
    }

    @Test
    fun eachRequiredLibraryAbsent_isMissing() {
        for (absent in NativeLibraryCheck.REQUIRED_LIBRARIES) {
            assertEquals(absent, State.MISSING, check(NativeLibraryCheck.REQUIRED_LIBRARIES - absent))
        }
    }

    @Test
    fun requiredSet_coversStartupLibrariesOnly() {
        val required = NativeLibraryCheck.REQUIRED_LIBRARIES
        assertTrue(required.containsAll(listOf("sdklib", "dash_sdk_jni", "dashjbls", "pthread")))
        // dashj's X11 falls back to Java hashing without its library.
        assertFalse("x11" in required)
    }

    @Test
    fun lookupThrows_isUnknown() {
        assertEquals(State.UNKNOWN, NativeLibraryCheck.inspect { throw IllegalStateException("boom") })
    }

    @Test
    fun lookupThrowsLinkageError_isUnknown() {
        assertEquals(State.UNKNOWN, NativeLibraryCheck.inspect { throw NoSuchMethodError("findLibrary") })
    }

    @Test
    fun lookupThrowsAfterAMiss_isUnknown() {
        var calls = 0
        val state = NativeLibraryCheck.inspect {
            if (calls++ == 0) null else throw SecurityException("denied")
        }
        assertEquals(State.UNKNOWN, state)
    }

    @Test
    fun crashReportingComponents_runOnAnIncompleteInstall() {
        val factory = WalletAppComponentFactory.Companion
        assertTrue(factory.isCrashReportingComponent("com.google.firebase.provider.FirebaseInitProvider"))
        assertTrue(
            factory.isCrashReportingComponent(
                "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService"
            )
        )
        assertTrue(
            factory.isCrashReportingComponent(
                "com.google.android.datatransport.runtime.scheduling.jobscheduling." +
                    "AlarmManagerSchedulerBroadcastReceiver"
            )
        )
        assertFalse(factory.isCrashReportingComponent("de.schildbach.wallet.service.BootstrapReceiver"))
        assertFalse(factory.isCrashReportingComponent("androidx.work.impl.background.systemjob.SystemJobService"))
        assertFalse(factory.isCrashReportingComponent("androidx.startup.InitializationProvider"))
    }
}
