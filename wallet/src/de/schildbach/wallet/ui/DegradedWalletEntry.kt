package de.schildbach.wallet.ui

import android.app.Activity
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import de.schildbach.wallet.WalletApplication
import kotlinx.coroutines.launch
import java.util.function.Consumer

/**
 * The launch's wallet load is still running: hand this screen over to
 * OnboardingActivity, which shows the splash and waits for the load without
 * blocking the main thread, then routes as usual. Returns false, doing
 * nothing, when no launch load is running. Call it before anything that reads
 * the wallet, from a [de.schildbach.wallet.WalletLoadAware] screen.
 *
 * The intent this screen was started with is opened again once the wallet
 * is loaded (a payment or App Connect link, a shortcut). The copy keeps this
 * screen's own component, its action, data, type and extras, and nothing that
 * grants access to content.
 */
internal fun Activity.redirectWhileWalletLoads(application: WalletApplication): Boolean {
    if (!handsOverWhileWalletLoads(application, restoring = false)) return false

    application.setPendingEntryIntent(entryIntentCopy(intent, componentName))
    setResult(Activity.RESULT_CANCELED)
    startActivity(
        OnboardingActivity.createIntent(this).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        )
    )
    finish()
    return true
}

/**
 * Whether this screen hands over to the loading screen
 * ([redirectWhileWalletLoads]): the launch's wallet load is running, and
 * nothing would be lost by finishing this screen and opening its intent again
 * later. Not when another app started it for a result (the result goes back
 * to this screen's caller), and not when its intent carries access to content
 * (a grant belongs to this screen, and the copy carries none): such a screen
 * waits for the load as it did before, on the main thread. And not when the
 * system is restoring it ([restoring]: a saved state after the process
 * died): its saved state (a payment under review) is not in its intent, so
 * it waits in place too and keeps that state.
 *
 * Decided before super.onCreate, which restores saved fragments: some of them
 * read the wallet as they attach. A screen that hands over passes a null
 * state to super.onCreate.
 */
internal fun Activity.handsOverWhileWalletLoads(application: WalletApplication?, restoring: Boolean): Boolean =
    !restoring &&
        application != null &&
        application.isLaunchWalletLoadInProgress &&
        callingActivity == null &&
        !carriesContentAccess(intent)

/** The intent grants, or points at, content another app owns. */
internal fun carriesContentAccess(intent: Intent?): Boolean {
    if (intent == null) return false
    val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    return intent.flags and grants != 0 ||
        intent.clipData != null ||
        ContentResolver.SCHEME_CONTENT == intent.data?.scheme
}

/**
 * The entry intent to open again after the load: [component] (this app's own
 * screen) with the original action, data, type and extras. No flags and no
 * ClipData, so it grants nothing.
 */
internal fun entryIntentCopy(original: Intent, component: ComponentName): Intent =
    Intent(original.action).apply {
        setDataAndType(original.data, original.type)
        original.extras?.let { putExtras(it) }
        setComponent(component)
    }

/**
 * Runs [then] now, or, while the launch's wallet load is still running, once
 * it has finished: without blocking the main thread, so this screen stays
 * responsive (Back closes it) for the seconds a large wallet takes to parse.
 * For a transparent [de.schildbach.wallet.WalletLoadAware] screen that must
 * keep its caller (a result, a share's content grant) instead of handing over
 * to the loading screen. [then] does not run once this screen is finishing.
 *
 * After a wait, [then] runs only once this screen is in front again
 * (resumed): it navigates on at once, which must not bring the wallet back
 * over an app the user switched to while the wallet loaded.
 */
internal fun ComponentActivity.afterLaunchWalletLoad(application: WalletApplication, then: () -> Unit) {
    val waiter = Consumer<Boolean> {
        if (!isFinishing && !isDestroyed) {
            lifecycleScope.launch { withResumed { if (!isFinishing) then() } }
        }
    }
    if (!application.whenLaunchWalletLoadFinishes(waiter)) {
        then()
        return
    }
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            application.removeLaunchWalletLoadCallback(waiter)
        }
    })
}

/** A recovered wallet can exist in memory without being safe to use yet. */
internal fun Activity.redirectDegradedWallet(application: WalletApplication): Boolean {
    if (!application.isWalletLoadDegraded) return false

    setResult(Activity.RESULT_CANCELED)
    startActivity(
        OnboardingActivity.createIntent(this).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        )
    )
    finish()
    return true
}

/**
 * What the degraded startup screen offers. Report and Close are always there;
 * these are the parts that depend on why the launch is degraded.
 */
internal data class DegradedScreenActions(
    val showWipeRecoveryMessage: Boolean,
    val offerSafeModeRetry: Boolean,
    val offerSeedRecovery: Boolean,
    /** Report is the main action, not a secondary one under another CTA. */
    val reportIsPrimary: Boolean,
    val autoShowReport: Boolean
)

/**
 * An unfinished or unverified wipe takes precedence over every other recovery
 * action. A wallet created, restored or loaded under its marker could be
 * deleted by the next launch, or could hide what is left of the old one, so
 * that screen leaves only report and close.
 */
internal fun degradedScreenActions(
    wipeRecoveryRequired: Boolean,
    safeMode: Boolean,
    recoveryFromSeedNeeded: Boolean,
    firstShow: Boolean
): DegradedScreenActions {
    if (wipeRecoveryRequired) {
        return DegradedScreenActions(
            showWipeRecoveryMessage = true,
            offerSafeModeRetry = false,
            offerSeedRecovery = false,
            reportIsPrimary = true,
            autoShowReport = false
        )
    }
    return DegradedScreenActions(
        showWipeRecoveryMessage = false,
        offerSafeModeRetry = safeMode && !recoveryFromSeedNeeded,
        offerSeedRecovery = recoveryFromSeedNeeded,
        reportIsPrimary = !recoveryFromSeedNeeded && !safeMode,
        autoShowReport = firstShow
    )
}
