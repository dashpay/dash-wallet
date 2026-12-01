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

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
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
 * super.onCreate(if (waiting) null else wait.stateToRestore(savedInstanceState))
 * if (waiting) { wait.hold(this); return }
 * wait.restoreDeliveredIntent(this)
 * ```
 * plus [onNewIntent] and [onSaveInstanceState] from the activity's own, and a
 * check of [waiting] in every other callback the activity overrides: the
 * waiting screen is started, resumed, paused and stopped like any other, with
 * none of its own setup done.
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
     * Whether this screen waits: the launch's wallet load is running. Keeps
     * [savedInstanceState] to save again while it waits.
     */
    fun begin(application: Application?, savedInstanceState: Bundle?): Boolean {
        val status = application as? LaunchWalletLoadStatus
        waiting = status?.isLaunchWalletLoadInProgress == true
        if (waiting) {
            this.status = status
            heldState = savedInstanceState
        }
        return waiting
    }

    /**
     * The state to pass to super.onCreate when not waiting: [savedInstanceState]
     * without this class's own entry. Call [restoreDeliveredIntent] after super.onCreate.
     */
    fun stateToRestore(savedInstanceState: Bundle?): Bundle? {
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_DELIVERED_INTENT)) {
            deliveredIntent = BundleCompat.getParcelable(savedInstanceState, KEY_DELIVERED_INTENT, Intent::class.java)
            savedInstanceState.remove(KEY_DELIVERED_INTENT)
        }
        return savedInstanceState
    }

    /**
     * After super.onCreate when not waiting: an intent delivered while the
     * screen waited becomes its intent, as it would have without the wait.
     * It comes from this app's own saved state, never from an extra.
     */
    fun restoreDeliveredIntent(activity: ComponentActivity) {
        deliveredIntent?.let { activity.intent = it }
        deliveredIntent = null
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

    /** From the activity's onNewIntent: while waiting, it is the intent to handle afterwards. */
    fun onNewIntent(activity: ComponentActivity, intent: Intent?) {
        if (waiting && intent != null) {
            activity.intent = intent
            deliveredIntent = intent
        }
    }

    /**
     * From the activity's onSaveInstanceState, after super: while waiting, the
     * saved state is the one the screen was created with (its own is empty),
     * so the recreated screen, or one restored after a process death, gets it.
     */
    fun onSaveInstanceState(outState: Bundle) {
        if (!waiting) return
        heldState?.let { outState.putAll(it) }
        deliveredIntent?.let { outState.putParcelable(KEY_DELIVERED_INTENT, it) }
    }

    companion object {
        private const val KEY_DELIVERED_INTENT = "org.dash.wallet.common.launch_wait.delivered_intent"
    }
}
