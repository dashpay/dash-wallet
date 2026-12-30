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

import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import dalvik.system.BaseDexClassLoader

/**
 * Whether the app's class loader can find the native libraries the wallet cannot
 * run without.
 *
 * Google Play installs the app as a base APK plus a `config.<abi>` split that holds
 * every `.so` file. A device that installs only the base APK (copied off another
 * phone, pulled by an APK extractor, installed by an emulator or a "virtual phone"
 * app) has none of them, and the first `System.loadLibrary` kills the process
 * before any UI. [WalletAppComponentFactory] asks this check once per process and,
 * only on [State.MISSING], starts inert components and a reinstall screen instead
 * of the wallet.
 *
 * The check asks the class loader's [BaseDexClassLoader.findLibrary], the lookup
 * `System.loadLibrary` itself uses, so it sees exactly the paths of the ABI that
 * Android selected for this install. It never loads a library.
 */
object NativeLibraryCheck {

    enum class State {
        /** The class loader finds every required library. */
        PRESENT,

        /** The class loader answered, and at least one required library is not there. */
        MISSING,

        /** The check could not run: start normally. */
        UNKNOWN
    }

    private const val TAG = "NativeLibraryCheck"

    /**
     * Libraries (as `System.loadLibrary` names them) whose absence makes startup
     * fail: the Platform SDK's two, dashj's BLS, and the `libpthread.so` that BLS
     * lists as a dependency. dashj's X11 is not here: it falls back to Java hashing
     * when its library is missing.
     */
    val REQUIRED_LIBRARIES = listOf("sdklib", "dash_sdk_jni", "dashjbls", "pthread")

    @Volatile
    private var processState: State? = null

    @Volatile
    private var processDetails: String = ""

    /** True only when this process's check affirmatively found the libraries missing. */
    val isIncompleteInstall: Boolean
        get() = processState == State.MISSING

    /** Non-sensitive description of the install for diagnostics: ABIs, split names, missing libraries. */
    val details: String
        get() = processDetails

    /**
     * Runs the check for this process the first time it is called; later calls are
     * no-ops. Never throws: a failure is [State.UNKNOWN], which starts the app normally.
     *
     * @param classLoader the app's class loader, as the system passes it to
     *   [android.app.AppComponentFactory.instantiateClassLoader]
     */
    @Synchronized
    fun inspectOnce(classLoader: ClassLoader, appInfo: ApplicationInfo) {
        if (processState != null) {
            return
        }
        val missing = ArrayList<String>()
        val state = if (classLoader is BaseDexClassLoader) {
            inspect { name -> classLoader.findLibrary(name).also { if (it == null) missing.add(name) } }
        } else {
            State.UNKNOWN
        }
        processDetails = "abis=${Build.SUPPORTED_ABIS?.toList().orEmpty()} " +
            "splits=${appInfo.splitNames?.toList().orEmpty()} missing=$missing"
        processState = state
        if (state != State.PRESENT) {
            Log.w(TAG, "native libraries: $state ($processDetails)")
        }
    }

    /**
     * The check itself, free of Android state so it can be unit-tested.
     *
     * @param findLibrary the path of a library by its `System.loadLibrary` name, or
     *   null when the class loader cannot find it
     */
    internal fun inspect(findLibrary: (String) -> String?): State {
        var allFound = true
        for (name in REQUIRED_LIBRARIES) {
            val path = try {
                findLibrary(name)
            } catch (e: Exception) {
                Log.w(TAG, "native library lookup failed; starting normally", e)
                return State.UNKNOWN
            } catch (e: LinkageError) {
                Log.w(TAG, "native library lookup failed; starting normally", e)
                return State.UNKNOWN
            }
            if (path == null) {
                allFound = false
            }
        }
        return if (allFound) State.PRESENT else State.MISSING
    }
}
