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

package de.schildbach.wallet.ui.more.connections.sign

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import de.schildbach.wallet_test.R
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.math.BigInteger
import java.time.Duration

/** Draws the sheet as the smallest supported screen shows it, 720 x 1280 pixels. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [29], qualifiers = "w360dp-h640dp-xhdpi")
class SignRequestSheetTest {
    private val ends = listOf(
        SignEnd.Confirmed,
        SignEnd.AlreadyDone,
        SignEnd.Pending,
        SignEnd.NotSent,
        SignEnd.Stale,
        SignEnd.NotEnoughCredits(),
        SignEnd.NotEnoughCredits(OFFER, SendBalance.CORE),
        SignEnd.TopUpUnknown,
        SignEnd.Rejected("The document already exists"),
        SignEnd.Expired,
        SignEnd.TooFarAhead,
        SignEnd.WrongNetwork(DashConnectNetwork.MAINNET, DashConnectNetwork.TESTNET),
        SignEnd.Invalid,
        SignEnd.Unsupported,
        SignEnd.WrongIdentity(OWNER, OTHER_IDENTITY),
        SignEnd.OtherIdentity(OWNER, "alice"),
        SignEnd.WrongIdentity(OWNER, OTHER_IDENTITY, "alice", "bob"),
        SignEnd.NotHeld(OWNER),
        SignEnd.NoEligibleKey,
        SignEnd.SigningFailed,
        SignEnd.Unavailable,
        SignEnd.RecordsUnavailable
    )
    private val host = "example.app"
    private var controller = Robolectric.buildActivity(ComponentActivity::class.java)

    @Before
    fun setUp() {
        // Frames follow the clock; otherwise the endless progress animation keeps the looper busy for ever.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(FRAME)
    }

    @After
    fun tearDown() {
        controller.close()
        // Compose has one dispatcher for the whole process. A frame of the progress indicator that is
        // still waiting when Robolectric clears the queue would leave it stuck for the next test.
        shadowOf(Looper.getMainLooper()).idleFor(FRAME.multipliedBy(2))
    }

    private fun string(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    /** The texts and buttons of the sheet, once it has been drawn. */
    private fun draw(
        state: SignRequestUIState,
        actions: SignSheetActions = SignSheetActions(),
        fontScale: Float = 1f,
        dark: Boolean = false,
        anotherArrived: Boolean = false
    ): Drawn {
        controller.close()
        RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
        RuntimeEnvironment.setFontScale(fontScale)
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        view.setContent {
            // The box takes the size of the screen, so that the sheet can be smaller.
            DashWalletTheme {
                Box { SignRequestSheet(state, actions, Modifier.heightIn(max = SHEET.dp), anotherArrived) }
            }
        }
        controller.get().setContentView(view)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        view.draw(Canvas(Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)))
        return Drawn(view)
    }

    private class Drawn(private val view: View) {
        private val nodes get() = ((view as ComposeView).getChildAt(0) as ViewRootForTest)
            .semanticsOwner.unmergedRootSemanticsNode.descendants()
        val density = view.resources.displayMetrics.density
        val width = view.width.toFloat()
        val texts get() = nodes.filter { it.text != null }

        /** Rows that open on a tap have more than one text, and a choice is no button. */
        val buttons get() = nodes.filter {
            SemanticsActions.OnClick in it.config &&
                it.config.getOrNull(SemanticsProperties.Role) != Role.RadioButton &&
                it.descendants().count { child -> child.text != null } == 1
        }
        val choices get() = nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }

        fun text(text: String) = texts.single { it.text == text }
        fun has(text: String) = texts.any { it.text == text }
        fun button(text: String) = buttons.single { it.label.text == text }
    }

    private fun assertButtonsShowAllOfTheirText(drawn: Drawn) = drawn.buttons.forEach { button ->
        val label = button.label
        val layouts = mutableListOf<TextLayoutResult>()
        label.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        val layout = layouts.single()
        // Not hasVisualOverflow: for a plain Text it compares the width with the paragraph's, which is
        // the width on offer and not the width of the text.
        assertFalse("${label.text} is cut off at the bottom", layout.didOverflowHeight)
        for (line in 0 until layout.lineCount) {
            assertFalse("${label.text} is shortened", layout.isLineEllipsized(line))
            val width = layout.getLineRight(line) - layout.getLineLeft(line)
            assertTrue("${label.text} is cut off at the side", width <= label.size.width + 1)
        }
        assertEquals(label.text!!.length, layout.getLineEnd(layout.lineCount - 1))
        assertTrue(label.text, button.bounds.contains(label.bounds))
    }

    @Test
    fun `every end is drawn, in light and dark and with the largest text`() {
        assertEquals(SignEnd::class.java.declaredClasses.toSet(), ends.map { it.javaClass }.toSet())
        for (end in ends) {
            for (state in listOf(
                SignRequestUIState(end = end),
                SignRequestUIState(end = end, returnHost = host),
                SignRequestUIState(end = end, returnHost = host, isResuming = true)
            )) {
                draw(state)
                draw(state, dark = true)
                val drawn = draw(state, fontScale = 2f)
                assertButtonsShowAllOfTheirText(drawn)
                val offersReturn = state.returnHost != null && end.status != null
                assertEquals(host, offersReturn, drawn.has(string(R.string.dashpay_sign_return_to, host)))
            }
        }
    }

    @Test
    fun `every step before the end is drawn`() {
        val states = SignStep.entries.map { SignRequestUIState(review = review(), step = it, returnHost = host) } +
            SignRequestUIState() + SignRequestUIState(isResuming = true)
        for (state in states) {
            draw(state)
            draw(state, dark = true)
            assertButtonsShowAllOfTheirText(draw(state, fontScale = 2f))
        }
    }

    @Test
    fun `buttons keep their height at the normal text size`() {
        val drawn = draw(SignRequestUIState(review = review()))
        assertEquals(2, drawn.buttons.size)
        drawn.buttons.forEach { assertEquals(48f, it.bounds.height / drawn.density, 0.5f) }
    }

    @Test
    fun `a long website name is shown whole and leaves room for the message and close`() {
        val longHost = "a-rather-long-name-for-a-website.that-nobody-would-type.example.app"
        for (fontScale in listOf(1f, 2f)) {
            val drawn = draw(SignRequestUIState(end = SignEnd.Pending, returnHost = longHost), fontScale = fontScale)
            assertButtonsShowAllOfTheirText(drawn)
            assertTrue(drawn.has(string(R.string.dashpay_sign_return_to, longHost)))
            val title = drawn.text(string(R.string.dashpay_sign_pending_title))
            assertEquals(title.bounds, title.boundsInRoot)
            // Close is on the sheet, or can be scrolled there.
            val close = drawn.button(string(R.string.button_close))
            val buttons = generateSequence(close) { it.parent }.first { SemanticsActions.ScrollBy in it.config }
            val canScroll = buttons.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
            assertTrue(buttons.boundsInRoot.bottom <= SHEET * drawn.density)
            assertTrue(close.bounds.bottom - canScroll <= buttons.boundsInRoot.bottom)
        }
    }

    @Test
    fun `a short end is centred`() {
        val drawn = draw(SignRequestUIState(end = SignEnd.Confirmed))
        for (text in listOf(R.string.dashpay_sign_confirmed_title, R.string.dashpay_sign_confirmed_message)) {
            assertEquals(drawn.width / 2, drawn.text(string(text)).bounds.center.x, 1f)
        }
    }

    @Test
    fun `only close works while a stored request is checked again`() {
        var closed = 0
        val actions = SignSheetActions(onClose = { closed++ })
        val drawn = draw(SignRequestUIState(end = SignEnd.Pending, returnHost = host, isResuming = true), actions)
        val close = string(R.string.button_close)
        assertEquals(
            listOf(close),
            drawn.buttons.filter { SemanticsProperties.Disabled !in it.config }.map { it.label.text }
        )
        assertEquals(3, drawn.buttons.size)
        drawn.button(close).config[SemanticsActions.OnClick].action!!()
        assertEquals(1, closed)
    }

    @Test
    fun `a request for another identity names both and leads back to the website`() {
        fun message(end: SignEnd, returnHost: String?) =
            draw(SignRequestUIState(end = end, returnHost = returnHost)).run {
                assertTrue(has(string(R.string.dashpay_sign_identity_title)))
                texts.map { it.text!! }
            }
        val named = SignEnd.WrongIdentity(OWNER, OTHER_IDENTITY, "alice", "bob")
        assertTrue(
            "example.app requested a signature from alice, but this wallet uses bob. " +
                "Sign in to example.app as bob and try again." in message(named, host)
        )
        assertTrue(
            "The app requested a signature from alice, but this wallet uses bob. " +
                "Sign in to the app as bob and try again." in message(named, null)
        )
        assertTrue(
            message(SignEnd.WrongIdentity(OWNER, OTHER_IDENTITY), host).any { "2GbdA" in it && "64VKC" in it }
        )
        fun buttons(returnHost: String?) =
            draw(SignRequestUIState(end = named, returnHost = returnHost)).buttons.map { it.label.text }
        val stay = string(R.string.dashpay_sign_stay_in_wallet)
        assertEquals(listOf(string(R.string.dashpay_sign_return_to, host), stay), buttons(host))
        assertEquals(listOf(string(R.string.button_close)), buttons(null))
    }

    @Test
    fun `an unknown key and unreadable records are told apart`() {
        val unavailable = string(R.string.dashpay_sign_unavailable_message)
        val records = string(R.string.dashpay_sign_records_message)
        assertTrue(draw(SignRequestUIState(end = SignEnd.Unavailable)).run { has(unavailable) && !has(records) })
        assertTrue(draw(SignRequestUIState(end = SignEnd.RecordsUnavailable)).run { has(records) && !has(unavailable) })
    }

    @Test
    fun `a kind without its own description is named in words`() {
        for (kind in listOf("MasternodeVote", "ContractUserModeration", "ContractFeeClaim")) {
            val drawn = draw(SignRequestUIState(review = plainReview(kind)))
            assertFalse(kind, drawn.has(string(R.string.dashpay_sign_do_other)))
        }
        assertTrue(draw(SignRequestUIState(review = plainReview("NewKind"))).has("NewKind"))
    }

    @Test
    fun `a risky request says why, and that it needs the PIN`() {
        fun drawnWith(vararg effects: SignEffect) = draw(SignRequestUIState(review = plainReview(*effects)))
        fun Drawn.hasPart(id: Int) = texts.any { string(id) in it.text!! }

        val critical = drawnWith(SignEffect.KeyAdded(KEY.copy(securityLevel = SecurityLevel.MASTER)))
        assertTrue(critical.has(string(R.string.dashpay_sign_risk_critical)))
        assertTrue(critical.hasPart(R.string.dashpay_sign_master_message))
        assertTrue(critical.has(string(R.string.dashpay_sign_risk_adds_master)))
        assertTrue(critical.has(string(R.string.dashpay_sign_risk_pin)))

        val high = drawnWith(SignEffect.Shield(BigInteger.TEN))
        assertTrue(high.has(string(R.string.dashpay_sign_risk_high)))
        assertFalse(high.hasPart(R.string.dashpay_sign_master_message))

        val normal = drawnWith(SignEffect.CreditTransfer(BigInteger.TEN, OTHER_IDENTITY))
        assertFalse(normal.has(string(R.string.dashpay_sign_risk_pin)))
    }

    @Test
    fun `a shortfall names what is missing and offers only the balances that can pay it`() {
        val selected = mutableListOf<SendBalance>()
        val actions = SignSheetActions(onSelectSource = { selected += it })
        val end = SignEnd.NotEnoughCredits(OFFER, SendBalance.CORE)
        val drawn = draw(SignRequestUIState(end = end), actions)
        assertTrue(drawn.has("Your identity needs 0.49 DASH more"))
        assertTrue(drawn.has("1.14 DASH available") && drawn.has("0.5 DASH available"))
        assertEquals(listOf(true, false), drawn.choices.map { it.config[SemanticsProperties.Selected] })
        assertTrue(drawn.has(string(R.string.dashpay_sign_top_up_send)))
        drawn.choices.last().config[SemanticsActions.OnClick].action!!()
        assertEquals(listOf(SendBalance.SHIELDED), selected)

        val warning = string(R.string.dashpay_sign_top_up_may_repeat)
        assertFalse(drawn.has(warning))
        val repeated = draw(SignRequestUIState(end = SignEnd.NotEnoughCredits(OFFER.copy(mayRepeat = true))))
        assertTrue(repeated.has(warning) && repeated.choices.size == 2)
        assertFalse("a balance is chosen first", repeated.has(string(R.string.dashpay_sign_top_up_send)))

        val broke = draw(SignRequestUIState(end = SignEnd.NotEnoughCredits(OFFER.copy(sources = emptyList()))))
        assertTrue(broke.choices.isEmpty())
        assertFalse(broke.has(string(R.string.dashpay_sign_pay_from)))
        assertFalse(broke.has(string(R.string.dashpay_sign_top_up_send)))
    }

    @Test
    fun `approving waits for the whole request to be read, and for a balance that can pay`() {
        fun canApprove(review: SignReviewState) = SemanticsProperties.Disabled !in
            draw(SignRequestUIState(review = review)).button(string(R.string.dash_connect_approve)).config
        val short = review().copy(topUp = OFFER, source = SendBalance.CORE)
        assertTrue(canApprove(review()) && canApprove(short))
        assertFalse(canApprove(short.copy(isSeen = false)))
        assertFalse(canApprove(short.copy(topUp = OFFER.copy(sources = emptyList()), source = null)))
    }

    @Test
    fun `a top-up is said to stay only when the request did not use it`() {
        val text = string(R.string.dashpay_sign_topped_up)
        val saysSo = ends.filter { draw(SignRequestUIState(end = it, isToppedUp = true)).has(text) }
        assertTrue(SignEnd.Stale in saysSo && SignEnd.Expired in saysSo)
        assertFalse(SignEnd.Confirmed in saysSo || SignEnd.AlreadyDone in saysSo || SignEnd.Pending in saysSo)
    }

    @Test
    fun `another identity of this wallet is named on the button that switches to it`() {
        var switched = 0
        val state = SignRequestUIState(end = SignEnd.OtherIdentity(OWNER, "alice"), returnHost = host)
        val drawn = draw(state, SignSheetActions(onSwitchIdentity = { switched++ }))
        drawn.button(string(R.string.dashpay_sign_switch_to, "alice")).config[SemanticsActions.OnClick].action!!()
        assertEquals(1, switched)
    }

    @Test
    fun `another request that arrives is announced on every state of the open sheet`() {
        val text = string(R.string.dash_connect_another_request)
        listOf(
            SignRequestUIState(),
            SignRequestUIState(review = review()),
            SignRequestUIState(review = review(), step = SignStep.SENDING),
            SignRequestUIState(end = SignEnd.Confirmed)
        ).forEach { state ->
            assertTrue(draw(state, anotherArrived = true).has(text))
            assertFalse(draw(state).has(text))
        }
    }

    /** Without the other warnings, so that the first screen shows the action. */
    private fun plainReview(vararg effects: SignEffect) = review().copy(
        summary = summary(effects.toList()),
        key = ReviewedKey(1, KeyPurpose.TRANSFER, SecurityLevel.CRITICAL)
    )

    private fun plainReview(kind: String) = plainReview(SignEffect.Other(kind))

    private fun summary(effects: List<SignEffect>, fields: List<String> = emptyList(), feeIncrease: Int = 0) =
        SignSummary(effects, fields, feeIncrease, signCost(effects, 100, feeIncrease))

    private fun review() = SignReviewState(
        summary = summary(
            listOf(SignEffect.CreditTransfer(BigInteger("100000000"), OTHER_IDENTITY), SignEffect.KeyAdded(KEY)),
            listOf("field: 1"),
            feeIncrease = 10
        ),
        identityId = OWNER,
        username = "alice",
        key = ReviewedKey(0, KeyPurpose.AUTHENTICATION, SecurityLevel.MASTER),
        claimedAppId = OTHER_IDENTITY,
        expiresAt = 2_000_000_000L,
        minutesLeft = 10,
        claimedHost = host,
        people = mapOf(OTHER_IDENTITY to SignPerson("olivia", isContact = true)),
        isSeen = true
    )

    private companion object {
        /** What the dialog leaves of the 640 dp for the sheet. */
        const val SHEET = 560
        val OFFER = TopUpOffer(
            Dash(49_000_000),
            Dash(49_060_000),
            listOf(TopUpSource(SendBalance.CORE, Dash(114_000_000)), TopUpSource(SendBalance.SHIELDED, Dash(50_000_000)))
        )
        val KEY = KeyDetails(
            9, KeyPurpose.AUTHENTICATION, SecurityLevel.CRITICAL, KeyType.ECDSA_SECP256K1, "02".repeat(33), null,
            budgetCredits = null, expiresAt = null, readOnly = false
        )
        val FRAME: Duration = Duration.ofMillis(16)
    }
}

private val SemanticsNode.text: String?
    get() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

private val SemanticsNode.label: SemanticsNode get() = descendants().single { it.text != null }

/** Where it is laid out, whether or not a scrolling parent cuts it off. */
private val SemanticsNode.bounds: Rect get() = Rect(positionInRoot, size.toSize())

private fun Rect.contains(other: Rect) =
    left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

private fun SemanticsNode.descendants(): List<SemanticsNode> = children.flatMap { listOf(it) + it.descendants() }
