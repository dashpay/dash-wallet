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

package de.schildbach.wallet.ui.payments.username

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.children
import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.FIXTURE_WALLET_ID_HEX
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.plannedForTest
import de.schildbach.wallet.ui.shielded.toFiatAt
import de.schildbach.wallet_test.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The username payment's confirm sheet, laid out with real text measurement: its warning is
 * visible in full (not merely composed) whenever Confirm is enabled, or scrolled to its end where
 * the window is too short for it, and the payment's details can always be scrolled to. Read from
 * Compose's own semantics tree, so it needs no Compose test library.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [29], qualifiers = "w1000dp-h1000dp-mdpi")
class UsernamePayConfirmSheetLayoutTest {
    private val earlier = ShieldedTipRecipient(ByteArray(32) { 1 }, ByteArray(43) { 5 })
    private val changed = ShieldedTipRecipientChange.Changed(earlier)
    private val maybePaid = ShieldedTipRecipientChange.MaybePaid(earlier)

    // The test's own frames: the app's frame clock does not outlive a Robolectric test.
    private val frameClock = BroadcastFrameClock()
    private val recomposer = Recomposer(Dispatchers.Unconfined + frameClock)
    private var frameTime = 0L

    private lateinit var activity: ActivityController<ComponentActivity>
    private var confirm by mutableStateOf(confirm(UsernamePayReview.Checking))

    @Before
    fun setUp() {
        CoroutineScope(Dispatchers.Unconfined + frameClock).launch { recomposer.runRecomposeAndApplyChanges() }
    }

    @After
    fun tearDown() {
        activity.close()
        recomposer.cancel()
    }

    private fun ready(change: ShieldedTipRecipientChange) = UsernamePayReview.Ready(
        ContactTipReview(
            FIXTURE_WALLET_ID_HEX,
            ShieldedTipReview(ShieldedTipRecipient(ByteArray(32) { 1 }, ByteArray(43) { 2 }), change, false),
            ShieldedPaySource.SHIELDED
        )
    )

    private fun confirm(
        review: UsernamePayReview,
        username: String = "bob",
        recipientCredits: Long = 1_000_000_000,
        rate: Fiat? = null
    ) = UsernamePayConfirm(
        generation = 1,
        recipient = ShieldedPayRecipient(username, "id", "Bob Lee", null),
        source = ShieldedPaySource.SHIELDED,
        plan = plannedForTest(1_000_000, recipientCredits, recipientCredits + 1_000_000),
        rate = rate,
        fiatCode = rate?.currencyCode,
        review = review
    )

    /** Shows the sheet in [width] x [height] dp (what the system bars leave of the window). */
    private fun show(width: Int, height: Int, fontScale: Float) {
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity.get().setContent(recomposer) {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                DashWalletTheme {
                    Box(Modifier.requiredSize(width.dp, height.dp)) {
                        UsernamePayConfirmSheet(confirm, onDismiss = {}, onConfirm = {})
                    }
                }
            }
        }
        idle()
    }

    /** One frame: the recomposition of what changed, then its layout. False when nothing was left to do. */
    private fun frame(): Boolean {
        Snapshot.sendApplyNotifications()
        val pending = frameClock.hasAwaiters
        frameClock.sendFrame(++frameTime * 16_000_000L)
        composeRoot().measureAndLayoutForTest()
        return pending
    }

    /** Runs frames until nothing changes, checking after each that Confirm never outruns the warning. */
    private fun idle(warning: String? = null) {
        shadowOf(Looper.getMainLooper()).idle()
        repeat(MAX_FRAMES) {
            if (!frame()) return
            if (warning != null && confirmEnabled) {
                assertTrue("Confirm enabled before the warning shows", textNode(warning)?.isWhollyVisible() == true)
            }
        }
    }

    private fun composeRoot(): RootForTest {
        fun find(view: View): RootForTest? = view as? RootForTest
            ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull { find(it) }
        return checkNotNull(find(activity.get().window.decorView)) { "no Compose root" }
    }

    private fun nodes(merged: Boolean): List<SemanticsNode> =
        composeRoot().semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged)

    private fun SemanticsNode.says(text: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun textNode(text: String): SemanticsNode? = nodes(merged = false).firstOrNull { it.says(text) }

    private fun button(text: Int): SemanticsNode = nodes(merged = true).single {
        it.says(string(text)) && it.config.getOrNull(SemanticsProperties.Role) == Role.Button
    }

    private val confirmEnabled: Boolean
        get() = button(R.string.button_confirm).config.getOrNull(SemanticsProperties.Disabled) == null

    private fun string(id: Int, vararg args: Any) = activity.get().getString(id, *args)

    private val changedText get() = string(R.string.username_pay_confirm_recipient_changed, "bob")
    private val maybePaidText get() = string(R.string.username_pay_confirm_maybe_paid)

    /** Whether nothing (a scrolling parent, the screen's edge) cuts this node off. */
    private fun SemanticsNode.isWhollyVisible(): Boolean =
        size.height > 0 && boundsInRoot == Rect(positionInRoot, Size(size.width.toFloat(), size.height.toFloat()))

    private fun assertButtonsVisible(what: String) {
        assertTrue("$what: Cancel", button(R.string.button_cancel).isWhollyVisible())
        assertTrue("$what: Confirm", button(R.string.button_confirm).isWhollyVisible())
    }

    /** 360x640 and 640x360 windows, less a 24dp status and (portrait) a 48dp navigation bar. */
    private val smallScreens = listOf(360 to 568, 640 to 336)

    @Test
    fun theWarning_isWhollyVisible_withAnEnabledConfirm_onASmallScreen_withLargeText() {
        for ((width, height) in smallScreens) {
            for (fontScale in listOf(1f, 2f)) {
                for (change in listOf(changed, maybePaid)) {
                    val what = "${width}x$height at $fontScale, ${change.javaClass.simpleName}"
                    confirm = confirm(UsernamePayReview.Checking)
                    show(width, height, fontScale)
                    assertFalse("$what: checking", confirmEnabled)

                    confirm = confirm(ready(change))
                    val text = if (change == changed) changedText else maybePaidText
                    idle(warning = text)
                    if (width == 640 && fontScale == 2f) {
                        // Beside the warning not even one row would show: they scroll together.
                        assertFalse("$what: not read yet", confirmEnabled)
                        assertButtonsVisible(what)
                        scrollWarning(text, 10_000f)
                    }
                    val warning = textNode(text)!!
                    assertTrue("$what: ${warning.boundsInRoot} of ${warning.size}", warning.isWhollyVisible())
                    assertTrue("$what: enabled", confirmEnabled)
                    assertButtonsVisible(what)
                    activity.close()
                }
            }
        }
    }

    /** Scrolls the warning saying [text] by [dy] px, as an accessibility service (or a finger) does. */
    private fun scrollWarning(text: String, dy: Float) {
        val scroll = generateSequence(textNode(text)) { it.parent }
            .firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollBy) }
        assertEquals(true, scroll.action?.invoke(0f, dy))
        idle()
    }

    @Test
    fun aWindowTooShortForTheWarning_enablesConfirmOnlyAtTheWarningsEnd_withTheButtonsVisible() {
        confirm = confirm(ready(changed))
        show(360, 280, 2f)
        assertFalse(textNode(changedText)!!.isWhollyVisible())
        assertFalse("not read yet", confirmEnabled)
        assertButtonsVisible("at the start")

        scrollWarning(changedText, 20f)
        assertFalse("not at the end yet", confirmEnabled)
        assertButtonsVisible("part way")

        scrollWarning(changedText, 10_000f)
        val warning = textNode(changedText)!!
        assertEquals("its last line shows", warning.positionInRoot.y + warning.size.height, warning.boundsInRoot.bottom)
        assertTrue("read to the end", confirmEnabled)
        assertButtonsVisible("at the end")

        scrollWarning(changedText, -10_000f)
        assertFalse("scrolled back up", confirmEnabled)
    }

    /** Scrolls every scrolling parent of the text by [dy] px, the nearest one first. */
    private fun scrollTo(text: String, dy: Float) {
        generateSequence(textNode(text)) { it.parent }
            .mapNotNull { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }
            .toList()
            .forEach { it(0f, dy) }
        idle()
    }

    /** Whether some scroll position shows [text] in full. */
    private fun canBeScrolledIntoView(text: String): Boolean {
        scrollTo(text, -10_000f)
        repeat(200) {
            if (textNode(text)!!.isWhollyVisible()) return true
            scrollTo(text, 10f)
        }
        return false
    }

    @Test
    fun everyDetail_canBeScrolledIntoView_whereverConfirmCanBeEnabled() {
        for ((width, height) in listOf(360 to 280) + smallScreens) {
            for (fontScale in listOf(1f, 2f)) {
                for (change in listOf(changed, maybePaid)) {
                    val what = "${width}x$height at $fontScale, ${change.javaClass.simpleName}"
                    confirm = confirm(ready(change))
                    show(width, height, fontScale)
                    for (detail in listOf(
                        R.string.external_send_from,
                        R.string.external_send_to,
                        R.string.external_send_network_fee,
                        R.string.external_send_total
                    )) {
                        assertTrue("$what: ${string(detail)}", canBeScrolledIntoView(string(detail)))
                        assertButtonsVisible(what)
                    }
                    scrollWarning(if (change == changed) changedText else maybePaidText, 10_000f)
                    assertTrue("$what: enabled at the warning's end", confirmEnabled)
                    assertButtonsVisible(what)
                    activity.close()
                }
            }
        }
    }

    @Test
    fun anotherWarning_isNotReadYet_whenTheFirstWasScrolledToItsEnd() {
        confirm = confirm(ready(maybePaid))
        show(360, 280, 2f)
        scrollWarning(maybePaidText, 10_000f)
        assertTrue(confirmEnabled)

        // The shorter text: keeping the scroll position would leave it at its end.
        confirm = confirm(ready(changed))
        idle()
        assertFalse(confirmEnabled)
        assertFalse("from the top, above the warning", textNode(changedText)!!.isWhollyVisible())
        scrollWarning(changedText, 10_000f)
        assertTrue(confirmEnabled)
    }

    @Test
    fun theFiatAmount_isTheAmountScreens_andTheDashAmountStaysWhole() {
        val usd = Fiat.parseFiat("USD", "28.52")
        val eur = Fiat.parseFiat("EUR", "26.31")
        for ((dash, rate, fiat) in listOf(
            Triple("0.00512345", usd, "0.15"),
            Triple("0.00512345", eur, "0.13"),
            Triple("1.23456789", eur, "32.48"),
            Triple("12.5", usd, "356.50"),
            // Half a cent and just under it.
            Triple("0.005", Fiat.parseFiat("USD", "25"), "0.13"),
            Triple("0.00499999", Fiat.parseFiat("USD", "25"), "0.12"),
            // Under half a cent.
            Triple("0.0001", usd, "0.00"),
            Triple("0.00000001", usd, "0.00")
        )) {
            val what = "$dash at $rate"
            val amount = Dash.parse(dash)
            val typed = UsernamePayAmountUIState(amountText = dash, fiatCode = rate.currencyCode, rate = rate)
            assertEquals("$what: the amount screen", fiat, typed.secondaryAmountText)
            // The format of the success screen and History.
            assertEquals(what, fiat, Constants.LOCAL_FORMAT.format(amount.toFiatAt(rate)).toString())
            confirm = confirm(ready(ShieldedTipRecipientChange.New), recipientCredits = amount.duffs * 1_000, rate = rate)
            show(360, 640, 1f)
            val texts = nodes(merged = false).flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }
            assertTrue("$what: $texts", texts.any { it.filter { c -> c.isDigit() || c == '.' } == fiat })
            assertTrue("$what in full: $texts", texts.any { it.contains(if (dash == "12.5") "12.50" else dash) })
            activity.close()
        }
    }

    @Test
    fun withoutAWarning_confirmIsEnabled_evenInAShortWindow() {
        confirm = confirm(ready(ShieldedTipRecipientChange.New))
        show(360, 280, 2f)
        assertNull(textNode(changedText))
        assertNull(textNode(maybePaidText))
        assertTrue(confirmEnabled)
        assertButtonsVisible("no warning")
    }

    private companion object {
        const val MAX_FRAMES = 200
    }
}
