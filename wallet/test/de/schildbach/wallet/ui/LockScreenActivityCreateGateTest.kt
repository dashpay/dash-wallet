package de.schildbach.wallet.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.ui.transactions.TransactionResultActivity
import io.mockk.every
import io.mockk.mockk
import org.bitcoinj.wallet.Wallet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * LockScreenActivity.onCreate's early exit (degraded launch, or no wallet) used
 * to `return` from the superclass only: every subclass carried on after its
 * super.onCreate() call into a screen without a usable wallet. Subclasses now
 * build their screen in onCreateWithWallet(), which that early exit never
 * calls.
 *
 * The activities are created without the Hilt graph: each generated Hilt base
 * is marked injected, and the two collaborators the gate reads are set by
 * hand. Nothing else is injected, so a subclass that ran its setup anyway
 * would fail on its own uninitialised dependencies or missing extras.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class LockScreenActivityCreateGateTest {

    /** Records whether the template method ran. */
    class ProbeActivity : LockScreenActivity() {
        var createdWithWallet = false
        val skippedSetup: Boolean
            get() = skippedWalletSetup

        var recreateRequests = 0

        override fun onCreateWithWallet(savedInstanceState: Bundle?) {
            super.onCreateWithWallet(savedInstanceState)
            createdWithWallet = true
        }

        override fun recreate() {
            recreateRequests++
        }
    }

    @Test
    fun `a degraded launch redirects to onboarding and never runs the subclass setup`() {
        // A backup-recovered wallet whose primary save failed: in memory,
        // but not usable.
        val controller = buildWithoutHilt(ProbeActivity::class.java, degraded = true, wallet = mockk())
        val activity = controller.create().get()

        assertFalse(activity.createdWithWallet)
        assertTrue(activity.skippedSetup)
        assertTrue(activity.isFinishing)
        val redirect = shadowOf(activity).nextStartedActivity
        assertNotNull(redirect)
        assertEquals(OnboardingActivity::class.java.name, redirect.component?.className)
        assertEquals(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
            redirect.flags and (Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)

        // The system still drives the finishing activity through its lifecycle.
        controller.start().resume().pause().stop().destroy()
        assertFalse(activity.createdWithWallet)
    }

    @Test
    fun `no wallet finishes without a redirect and never runs the subclass setup`() {
        val controller = buildWithoutHilt(ProbeActivity::class.java, degraded = false, wallet = null)
        val activity = controller.create().get()

        assertFalse(activity.createdWithWallet)
        assertTrue(activity.skippedSetup)
        assertTrue(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
        controller.start().resume().pause().stop().destroy()
    }

    @Test
    fun `TransactionResultActivity does not build its binder after a degraded redirect`() {
        // Review finding (PR #1576): TransactionResultActivity continued into
        // its binder construction (walletData.wallet!!) after the redirect.
        // Its setup reads EXTRA_TX_ID, which this intent lacks, and its own
        // injected fields are unset, so running it would throw here.
        val controller = buildWithoutHilt(
            TransactionResultActivity::class.java,
            degraded = true,
            wallet = mockk<Wallet>()
        )
        val activity = controller.create().get()

        assertTrue(activity.isFinishing)
        assertEquals(
            OnboardingActivity::class.java.name,
            shadowOf(activity).nextStartedActivity?.component?.className
        )
        controller.start().resume().pause().stop().destroy()
    }

    @Test
    fun `while the launch load runs a screen waits in place behind the splash and is created again after it`() {
        val waiter = io.mockk.slot<java.util.function.Consumer<Boolean>>()
        val controller = buildWithoutHilt(ProbeActivity::class.java, degraded = false, wallet = null, loading = true, waiter = waiter)
        val activity = controller.create().start().resume().get()

        // Responsive and alive: no wallet read (it would wait for the parse
        // on the main thread), no setup, nothing started, not finishing.
        assertFalse(activity.createdWithWallet)
        assertTrue(activity.skippedSetup)
        assertFalse(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
        io.mockk.verify(exactly = 0) { activity.walletData.wallet }
        io.mockk.verify(exactly = 0) { activity.walletApplication.isWalletLoadDegraded }
        assertEquals(0, activity.recreateRequests)

        waiter.captured.accept(true)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("created again once the wallet has loaded", 1, activity.recreateRequests)
        controller.pause().stop().destroy()
    }

    /** A saved fragment that, like AddressBookActivity's lists, reads the wallet as it attaches. */
    class WalletReadingFragment : androidx.fragment.app.Fragment() {
        override fun onAttach(context: android.content.Context) {
            super.onAttach(context)
            attached++
        }

        companion object {
            var attached = 0
        }
    }

    @Test
    fun `while the launch load runs a restored screen restores nothing and keeps its saved state for later`() {
        val previous = Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        previous.get().supportFragmentManager.beginTransaction()
            .add(WalletReadingFragment(), "list").commitNow()
        val saved = Bundle()
        previous.saveInstanceState(saved)
        saved.putString("payment", "under review")
        WalletReadingFragment.attached = 0

        val waiting = buildWithoutHilt(ProbeActivity::class.java, degraded = false, wallet = null, loading = true)
        waiting.create(saved).start().resume()
        assertEquals("no saved fragment restored while the wallet loads", 0, WalletReadingFragment.attached)

        // What it saves while waiting (for its recreation, or a process
        // death) is the state it was created with.
        val held = Bundle()
        waiting.pause().stop().saveInstanceState(held)
        waiting.destroy()
        assertEquals("under review", held.getString("payment"))

        val recreated = buildWithoutHilt(ProbeActivity::class.java, degraded = false, wallet = null, loading = false)
        recreated.create(held)
        assertEquals("the recreated screen restores the saved fragment", 1, WalletReadingFragment.attached)
        recreated.destroy()
    }

    @Test
    fun `while the launch load runs a screen started for a result waits in place and keeps its caller`() {
        val controller = buildWithoutHilt(ProbeActivity::class.java, degraded = false, wallet = null, loading = true)
        shadowOf(controller.get()).setCallingActivity(
            android.content.ComponentName("org.example.shop", "org.example.shop.Checkout")
        )
        val activity = controller.create().get()

        // Not finished (which would answer its caller with a cancellation):
        // the same activity is created again once the wallet has loaded.
        assertFalse(activity.isFinishing)
        assertNotNull(activity.callingActivity)
        assertNull(shadowOf(activity).nextStartedActivity)
        io.mockk.verify(exactly = 0) { activity.walletApplication.isWalletLoadDegraded }
        controller.start().resume().pause().stop().destroy()
    }

    @Test
    fun `while the launch load runs a later payment link does not replace the one that opened the screen`() {
        val first = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("dash:yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U?amount=0.01"))
        val second = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("dash:yRdHYt6nG1ooQuXRHHgMNa2YxK4Y4AeqBR?amount=5"))
        val controller = buildWithoutHilt(ProbeActivity::class.java, degraded = false, wallet = null, loading = true)
        controller.get().intent = first
        controller.create().start().resume()

        // A screen that never handled new intents (a checkout) keeps its own.
        controller.newIntent(second)
        val held = Bundle()
        controller.pause().stop().saveInstanceState(held)
        controller.destroy()

        val recreated = buildWithoutHilt(ProbeActivity::class.java, degraded = false, wallet = null, loading = false)
        recreated.get().intent = first
        recreated.create(held)
        assertEquals(first.data, recreated.get().intent.data)
        recreated.destroy()
    }

    private fun <T : LockScreenActivity> buildWithoutHilt(
        type: Class<T>,
        degraded: Boolean,
        wallet: Wallet?,
        loading: Boolean = false,
        waiter: io.mockk.CapturingSlot<java.util.function.Consumer<Boolean>> = io.mockk.slot()
    ): ActivityController<T> {
        val controller = Robolectric.buildActivity(type)
        val activity = controller.get()
        markHiltInjected(activity)
        activity.walletApplication = mockk(relaxed = true) {
            every { isWalletLoadDegraded } returns degraded
            every { isLaunchWalletLoadInProgress } returns loading
            every { whenLaunchWalletLoadFinishes(capture(waiter)) } returns loading
        }
        val walletData = mockk<WalletData>(relaxed = true)
        every { walletData.wallet } returns wallet
        activity.walletData = walletData
        return controller
    }

    /** Every generated Hilt base in the hierarchy skips its inject(). */
    private fun markHiltInjected(activity: Activity) {
        var type: Class<*>? = activity.javaClass
        while (type != null && type != Activity::class.java) {
            if (type.simpleName.startsWith("Hilt_")) {
                type.getDeclaredField("injected").apply {
                    isAccessible = true
                    setBoolean(activity, true)
                }
            }
            type = type.superclass
        }
    }
}
