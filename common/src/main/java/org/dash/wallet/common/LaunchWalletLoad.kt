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

package org.dash.wallet.common

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.MainThread
import androidx.core.os.BundleCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch
import java.util.function.Consumer

/**
 * The launch's wallet load, as the application reports it. Every launch parses
 * the wallet off the main thread; on a large wallet that takes seconds.
 * Implemented by the wallet's Application.
 */
interface LaunchWalletLoadStatus {
    /**
     * This launch's own wallet load has not finished: reading the wallet now
     * would wait on the calling thread for the parse. Never waits; any thread.
     */
    val isLaunchWalletLoadInProgress: Boolean

    /**
     * Main thread: call [onDone] on the main thread once the load has
     * finished, either way (true when a usable wallet is loaded). Returns
     * false, and never calls it, when no load is in progress.
     */
    @MainThread
    fun whenLaunchWalletLoadFinishes(onDone: Consumer<Boolean>): Boolean

    /** Main thread: [onDone] no longer wants the answer (its screen was destroyed). */
    @MainThread
    fun removeLaunchWalletLoadCallback(onDone: Consumer<Boolean>)
}

/**
 * An activity that is created without waiting for the launch's wallet load.
 *
 * The wallet's Application makes every other activity wait for that load in
 * onActivityPreCreated, on the main thread. On Android 15+ the activity is the
 * focused app from the moment it is resumed, before it has a window, so a Back
 * press during that wait is an input-dispatch ANR (12.0.2 report; checked on
 * an API 35 emulator).
 *
 * An activity marked with this interface checks
 * [LaunchWalletLoadStatus.isLaunchWalletLoadInProgress] before anything that
 * reads the wallet (its own code, a base class's, a view model's, a restored
 * fragment's) and, while the load runs, waits for it without blocking the
 * main thread: in place ([LaunchWalletLoadWait]), or with
 * [afterLaunchWalletLoad] when it reads nothing until then. An activity that
 * never reads the wallet is marked with no more than that.
 */
interface WalletLoadAware

/**
 * Runs [then] now, or, while the launch's wallet load is still running, once
 * it has finished: without blocking the main thread, so this screen stays
 * responsive (Back closes it) for the seconds a large wallet takes to parse.
 * [then] does not run once this screen is finishing.
 *
 * After a wait, [then] runs only once this screen is in front again
 * (resumed): it navigates on at once, which must not bring the wallet back
 * over an app the user switched to while the wallet loaded.
 */
fun ComponentActivity.afterLaunchWalletLoad(status: LaunchWalletLoadStatus, then: () -> Unit) {
    val waiter = Consumer<Boolean> {
        if (!isFinishing && !isDestroyed) {
            lifecycleScope.launch { withResumed { if (!isFinishing) then() } }
        }
    }
    if (!status.whenLaunchWalletLoadFinishes(waiter)) {
        then()
        return
    }
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            status.removeLaunchWalletLoadCallback(waiter)
        }
    })
}

/**
 * A [WalletLoadAware] screen created while the launch's wallet load is still
 * running waits for it IN PLACE: it shows its own window (the splash) and
 * stays responsive (Back closes it), then is created again
 * ([ComponentActivity.recreate]) once the load has finished and it is in
 * front. Nothing is handed over, so nothing is lost: the recreated screen is
 * the same activity, with its caller (a result), its URI grants and its
 * intent, and with the saved state it was created with, held here and saved
 * again while it waits (also across a process death during the wait).
 *
 * Usage, in onCreate BEFORE super.onCreate (which restores saved fragments,
 * some of which read the wallet as they attach):
 * ```
 * val waiting = wait.begin(application, savedInstanceState)
 * val state = if (waiting) null else wait.stateToRestore(savedInstanceState)
 * super.onCreate(state)
 * if (waiting) { wait.hold(this); return }
 * wait.restoreDeliveredIntent(this)
 * // ... setup, reading `state`, never savedInstanceState ...
 * wait.redeliverResults { rc, result, data -> onActivityResult(rc, result, data) }
 * ```
 * plus [onNewIntent], [onSaveInstanceState], [onActivityResult] and
 * [onRequestPermissionsResult] from the activity's own, and a check of [waiting] in every other callback the
 * activity overrides: the waiting screen is started, resumed, paused and
 * stopped like any other, with none of its own setup done.
 */
class LaunchWalletLoadWait {
    /** The screen is waiting for the load; it skipped its own setup. */
    var waiting = false
        private set

    private var status: LaunchWalletLoadStatus? = null
    private var heldState: Bundle? = null

    /** The last intent delivered while waiting (onNewIntent), kept for the recreated screen. */
    private var deliveredIntent: Intent? = null

    /**
     * Activity results delivered while waiting (a restored screen whose
     * picker or permission request returned during the load), kept for the
     * recreated screen: the waiting screen has none of its own callbacks set
     * up to take them. Each holds the request code, result code and data.
     */
    private var results = ArrayList<Bundle>()

    /**
     * Whether this screen waits: the launch's wallet load is running. Keeps
     * [savedInstanceState] to save again while it waits.
     */
    fun begin(application: Application?, savedInstanceState: Bundle?): Boolean {
        val status = application as? LaunchWalletLoadStatus
        waiting = status?.isLaunchWalletLoadInProgress == true
        if (waiting) {
            this.status = status
            // Restored while waiting again (a process death during the wait):
            // what that wait kept carries over, and a screen first created
            // fresh is still one.
            heldState = savedInstanceState?.takeIf { !takeOwnEntries(it) }
        }
        return waiting
    }

    /**
     * The state to pass to super.onCreate when not waiting, and to read in the
     * rest of onCreate instead of [savedInstanceState]: without this class's
     * own entries, and null for a screen that was first created fresh and then
     * waited (its recreation gets a non-null bundle, but nothing was restored:
     * a payment link must still be parsed from the intent). Call
     * [restoreDeliveredIntent] after super.onCreate.
     */
    fun stateToRestore(savedInstanceState: Bundle?): Bundle? {
        if (savedInstanceState == null) return null
        return savedInstanceState.takeIf { !takeOwnEntries(it) }
    }

    /**
     * Moves this class's own entries out of [state] into this instance.
     * Returns true when the screen was first created fresh (nothing to restore).
     */
    private fun takeOwnEntries(state: Bundle): Boolean {
        if (state.containsKey(KEY_DELIVERED_INTENT)) {
            deliveredIntent = BundleCompat.getParcelable(state, KEY_DELIVERED_INTENT, Intent::class.java)
            state.remove(KEY_DELIVERED_INTENT)
        }
        if (state.containsKey(KEY_RESULTS)) {
            results = BundleCompat.getParcelableArrayList(state, KEY_RESULTS, Bundle::class.java) ?: ArrayList()
            state.remove(KEY_RESULTS)
        }
        val createdFresh = state.getBoolean(KEY_CREATED_FRESH)
        state.remove(KEY_CREATED_FRESH)
        return createdFresh
    }

    /**
     * After super.onCreate when not waiting: an intent delivered while the
     * screen waited becomes its intent, as it would have without the wait.
     * It comes from this app's own saved state, never from an extra.
     * Returns whether it did: that intent is new to the screen, unlike the
     * launching intent a restored screen is handed back (already handled).
     */
    fun restoreDeliveredIntent(activity: ComponentActivity): Boolean {
        val delivered = deliveredIntent ?: return false
        activity.intent = delivered
        deliveredIntent = null
        return true
    }

    /**
     * After super.onCreate(null) when waiting: show [background] (the splash)
     * and create the screen again once the load has finished and the screen
     * is in front.
     */
    fun hold(activity: ComponentActivity, @DrawableRes background: Int? = null) {
        val status = checkNotNull(status) { "hold() without a wait (begin() returned false)" }
        background?.let { activity.window.setBackgroundDrawableResource(it) }
        activity.afterLaunchWalletLoad(status) { activity.recreate() }
    }

    /**
     * From the activity's onNewIntent: while waiting, it is the intent to handle afterwards.
     * [onReplaced] gets the intent it replaces, when nothing has handled that one yet.
     */
    fun onNewIntent(
        activity: ComponentActivity,
        intent: Intent?,
        onReplaced: (replaced: Intent, newer: Intent) -> Unit = { _, _ -> }
    ) {
        if (waiting && intent != null) {
            // A restored screen has handled the intent it was launched with.
            val replaced = deliveredIntent ?: activity.intent.takeIf { heldState == null }
            replaced?.let { onReplaced(it, intent) }
            activity.intent = intent
            deliveredIntent = intent
        }
    }

    /**
     * From the activity's onActivityResult, before super: true when the screen
     * is waiting and kept the result for the recreated screen (then do not
     * call super, whose dispatch would find no callback and drop it).
     */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (!waiting) return false
        results.add(
            Bundle().apply {
                putInt(KEY_REQUEST_CODE, requestCode)
                putInt(KEY_RESULT_CODE, resultCode)
                putParcelable(KEY_DATA, data)
            }
        )
        return true
    }

    /**
     * From the activity's onRequestPermissionsResult, before super: true when
     * the screen is waiting and kept the answer for the recreated screen. Kept
     * as the activity result ComponentActivity makes of it for its permission
     * launchers, so [redeliverResults] reaches them the same way.
     */
    fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
        if (!waiting) return false
        // The request is answered: the held state's "request outstanding" flag
        // (saved before the process died) must not come back, or the
        // recreated screen would cancel every later permission request.
        heldState?.remove(KEY_FRAMEWORK_PERMISSION_REQUEST)
        val data = Intent()
            .putExtra(ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSIONS, permissions)
            .putExtra(ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, grantResults)
        return onActivityResult(requestCode, Activity.RESULT_OK, data)
    }

    /**
     * At the end of onCreate when not waiting: the results the waiting screen
     * kept, delivered once, after setup, to [deliver] (the activity's own
     * onActivityResult, which dispatches to its result launchers).
     */
    fun redeliverResults(deliver: (requestCode: Int, resultCode: Int, data: Intent?) -> Unit) {
        val kept = results
        results = ArrayList()
        kept.forEach {
            deliver(
                it.getInt(KEY_REQUEST_CODE),
                it.getInt(KEY_RESULT_CODE),
                BundleCompat.getParcelable(it, KEY_DATA, Intent::class.java)
            )
        }
    }

    /**
     * From the activity's onSaveInstanceState, after super: while waiting, the
     * saved state is the one the screen was created with (its own is empty),
     * so the recreated screen, or one restored after a process death, gets it,
     * with what was delivered while it waited.
     */
    fun onSaveInstanceState(outState: Bundle) {
        if (!waiting) return
        val held = heldState
        if (held != null) {
            outState.putAll(held)
        } else {
            outState.putBoolean(KEY_CREATED_FRESH, true)
        }
        deliveredIntent?.let { outState.putParcelable(KEY_DELIVERED_INTENT, it) }
        if (results.isNotEmpty()) outState.putParcelableArrayList(KEY_RESULTS, results)
    }

    companion object {
        private const val KEY_DELIVERED_INTENT = "org.dash.wallet.common.launch_wait.delivered_intent"
        /** Activity's own saved-state key for an outstanding permission request. */
        private const val KEY_FRAMEWORK_PERMISSION_REQUEST = "android:hasCurrentPermissionsRequest"
        private const val KEY_CREATED_FRESH = "org.dash.wallet.common.launch_wait.created_fresh"
        private const val KEY_RESULTS = "org.dash.wallet.common.launch_wait.results"
        private const val KEY_REQUEST_CODE = "request_code"
        private const val KEY_RESULT_CODE = "result_code"
        private const val KEY_DATA = "data"
    }
}
