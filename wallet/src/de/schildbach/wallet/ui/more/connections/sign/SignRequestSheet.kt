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

import android.content.res.Configuration
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.ui.compose_views.truncateMiddle
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import de.schildbach.wallet.ui.more.connections.protocol.SignOrigin
import de.schildbach.wallet.ui.more.connections.protocol.SignStatus
import de.schildbach.wallet_test.R
import kotlinx.coroutines.flow.first
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.SheetButton
import org.dash.wallet.common.ui.components.SheetButtonGroup
import org.dash.wallet.common.ui.components.Size
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.components.SystemMessage
import org.dash.wallet.common.ui.components.SystemMessageStyle
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.SecurityLevel
import java.math.BigInteger

private const val END_KEY = "end"

/**
 * Whether the whole request has been on the screen: the bottom of its last card has to have come into
 * view. [lastEnd] is null while that card is not laid out.
 */
internal fun isRequestSeen(lastEnd: Int?, viewportEnd: Int): Boolean = lastEnd != null && lastEnd <= viewportEnd

/** What the sheet's buttons do. */
class SignSheetActions(
    val onSeen: () -> Unit = {},
    val onApprove: () -> Unit = {},
    val onDeny: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onReturn: () -> Unit = {},
    val onSwitchIdentity: () -> Unit = {},
    val onSelectSource: (SendBalance) -> Unit = {},
    val onNoticeShown: () -> Unit = {},
    val onClose: () -> Unit = {}
)

/** The approval sheet of a `dashpay://sign` request, with the look of the App Connect one. */
@Composable
internal fun SignRequestSheet(
    state: SignRequestUIState,
    actions: SignSheetActions,
    modifier: Modifier = Modifier,
    anotherArrived: Boolean = false
) {
    Column(modifier.fillMaxWidth().padding(top = 30.dp)) {
        if (anotherArrived) {
            AnotherRequestNote(actions.onNoticeShown, Modifier.padding(horizontal = 40.dp).padding(top = 20.dp))
        }
        when {
            state.end != null -> EndContent(state, state.end, actions)
            state.step == SignStep.SENDING -> SendingContent(actions.onClose)
            state.review != null -> ReviewContent(state, state.review, actions)
            else -> CheckingContent(state.isResuming)
        }
    }
}

@Composable
private fun CheckingContent(isResuming: Boolean) {
    val colors = LocalDashColors.current
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 80.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        CircularProgressIndicator(color = colors.dashBlue, modifier = Modifier.size(36.dp))
        Text(
            stringResource(if (isResuming) R.string.dashpay_sign_resuming else R.string.dashpay_sign_checking),
            style = MyTheme.Typography.BodyMedium,
            color = colors.textSecondary,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ColumnScope.ReviewContent(state: SignRequestUIState, review: SignReviewState, actions: SignSheetActions) {
    val colors = LocalDashColors.current
    val summary = review.summary
    val working = state.step != SignStep.REVIEW
    // Not saved: after the process ended the request is checked anew and has to be read from the top.
    val list = remember { LazyListState() }
    if (!review.isSeen) {
        LaunchedEffect(summary) {
            snapshotFlow { list.layoutInfo }.first { layout ->
                val end = layout.visibleItemsInfo.firstOrNull { it.key == END_KEY }
                isRequestSeen(end?.let { it.offset + it.size }, layout.viewportEndOffset)
            }
            actions.onSeen()
        }
    }

    LazyColumn(
        state = list,
        modifier = Modifier
            .weight(1f, fill = false)
            // Lets the View-based bottom sheet see this scroll, so dragging down scrolls back up
            // instead of dismissing the sheet, which declines the request.
            .nestedScroll(rememberNestedScrollInteropConnection()),
        contentPadding = PaddingValues(horizontal = 40.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        item {
            Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.dashpay_sign_title),
                    style = MyTheme.Typography.HeadlineMediumBold,
                    color = colors.textPrimary,
                    modifier = Modifier.fillMaxWidth().semantics { heading() }
                )
                for (line in listOf(stringResource(R.string.dashpay_sign_subtitle), originText(review))) {
                    Text(line, style = MyTheme.Typography.BodyMedium, color = colors.textSecondary)
                }
            }
        }
        if (summary.isRisky) {
            item { RiskWarning(summary.risks, review.involvesMasterKey) }
        } else if (review.involvesMasterKey) {
            item { MasterKeyWarning() }
        }
        if (summary.feeIncreasePercent > 0) {
            item {
                Warning(
                    stringResource(R.string.dashpay_sign_fee_title),
                    stringResource(R.string.dashpay_sign_fee_message, summary.feeIncreasePercent)
                )
            }
        }
        item { EffectsTitle(summary) }
        items(summary.effects) { EffectCard(it, review.people) }
        if (summary.decodedFields.isNotEmpty()) {
            item { DecodedFieldsHeader() }
            items(summary.decodedFields) { DecodedField(it) }
        }
        item { SenderCard(review) }
        item(key = if (review.topUp == null) END_KEY else null) { SignerCard(review) }
        review.topUp?.let { offer ->
            item(key = END_KEY) { TopUpCard(offer, review.source, !working, actions.onSelectSource) }
        }
    }

    NoteText(state.note)
    // One line that is always there, so nothing moves when what it says changes.
    Text(
        when (state.step) {
            SignStep.TOPPING_UP -> stringResource(R.string.dashpay_sign_topping_up)
            SignStep.SIGNING -> stringResource(R.string.dashpay_sign_signing)
            SignStep.SENDING -> stringResource(R.string.dashpay_sign_sending)
            SignStep.REVIEW -> if (review.isSeen) {
                pluralStringResource(R.plurals.dashpay_sign_valid_for, review.minutesLeft, review.minutesLeft)
            } else {
                stringResource(R.string.dashpay_sign_read_request)
            }
        },
        style = MyTheme.Typography.Footnote,
        color = colors.textSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp).padding(top = 12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
    )
    SheetButtonGroup(
        primaryButton = SheetButton(
            text = stringResource(R.string.dash_connect_approve),
            style = Style.FilledBlue,
            isEnabled = !working && review.canApprove,
            isLoading = working,
            onClick = actions.onApprove
        ),
        secondaryButton = SheetButton(
            text = stringResource(if (working) R.string.button_close else R.string.dash_connect_deny),
            style = Style.TintedGray,
            isEnabled = state.canClose,
            onClick = actions.onDeny
        ),
        verticalPadding = 12.dp,
        growsWithText = true
    )
}

/** How the request came and where it leads, before anything else it says. */
@Composable
private fun originText(review: SignReviewState): String {
    val isLink = review.origin == SignOrigin.LINK
    return if (review.claimedHost == null) {
        stringResource(if (isLink) R.string.dashpay_sign_origin_link else R.string.dashpay_sign_origin_scan)
    } else {
        stringResource(
            if (isLink) R.string.dashpay_sign_origin_link_host else R.string.dashpay_sign_origin_scan_host,
            review.claimedHost
        )
    }
}

@Composable
private fun NoteText(note: SignNote?, modifier: Modifier = Modifier.padding(horizontal = 40.dp).padding(top = 12.dp)) {
    val text = when (note) {
        null -> return
        SignNote.CHANGED -> R.string.dashpay_sign_changed
        SignNote.TOP_UP_NOT_SENT -> R.string.dashpay_sign_top_up_not_sent
    }
    Box(modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Warning(stringResource(text))
    }
}

/** Another request came while this one is open. It is dropped, and this says so until it is tapped away. */
@Composable
internal fun AnotherRequestNote(onDismiss: () -> Unit, modifier: Modifier = Modifier) = SystemMessage(
    title = stringResource(R.string.dash_connect_another_request),
    modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    style = SystemMessageStyle.Yellow,
    icon = { Image(painterResource(R.drawable.ic_connect_warning), contentDescription = null) },
    primaryButtonText = stringResource(R.string.dash_connect_got_it),
    onPrimaryButtonClick = onDismiss
)

@Composable
internal fun Warning(title: String, message: String? = null) = SystemMessage(
    title = title,
    description = message,
    style = SystemMessageStyle.Yellow,
    icon = { Image(painterResource(R.drawable.ic_connect_warning), contentDescription = null) }
)

/** The request is on its way. The sheet can go; the result is there when the request is opened again. */
@Composable
private fun SendingContent(onClose: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    val colors = LocalDashColors.current
    Column(
        Modifier
            .weight(1f, fill = false)
            .fillMaxWidth()
            .nestedScroll(rememberNestedScrollInteropConnection())
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 40.dp, vertical = 60.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CircularProgressIndicator(
            color = colors.dashBlue,
            modifier = Modifier.padding(bottom = 8.dp).size(36.dp)
        )
        Text(
            stringResource(R.string.dashpay_sign_sending),
            style = MyTheme.Typography.HeadlineSmallBold,
            color = colors.textPrimary,
            textAlign = TextAlign.Center
        )
        Text(
            stringResource(R.string.dashpay_sign_sending_message),
            style = MyTheme.Typography.BodyMedium,
            color = colors.textSecondary,
            textAlign = TextAlign.Center
        )
    }
    DashButton(
        text = stringResource(R.string.button_close),
        style = Style.TintedGray,
        size = Size.Large,
        growsWithText = true,
        modifier = Modifier.padding(horizontal = 40.dp, vertical = 20.dp),
        onClick = onClose
    )
}

/** What an ended request says, and which buttons it needs besides returning and closing. */
private class EndText(
    @DrawableRes val icon: Int,
    val title: String,
    val message: String,
    val canRetry: Boolean = false,
    @StringRes val retryText: Int = R.string.dashpay_sign_try_again
)

@Composable
private fun endText(end: SignEnd): EndText? = when (end) {
    // Has a layout of its own.
    is SignEnd.WrongIdentity -> null
    SignEnd.Confirmed -> success(R.string.dashpay_sign_confirmed_title, R.string.dashpay_sign_confirmed_message)
    SignEnd.AlreadyDone ->
        success(R.string.dashpay_sign_already_done_title, R.string.dashpay_sign_already_done_message)
    SignEnd.Pending -> EndText(
        R.drawable.ic_hourglass_frame_1,
        stringResource(R.string.dashpay_sign_pending_title),
        stringResource(R.string.dashpay_sign_pending_message),
        canRetry = true,
        retryText = R.string.dashpay_sign_check_again
    )
    SignEnd.NotSent ->
        warning(R.string.dashpay_sign_not_sent_title, R.string.dashpay_sign_not_sent_message, canRetry = true)
    SignEnd.Stale -> warning(R.string.dashpay_sign_stale_title, R.string.dashpay_sign_stale_message)
    is SignEnd.NotEnoughCredits ->
        warning(R.string.dashpay_sign_credits_title, R.string.dashpay_sign_credits_message, canRetry = true)
    SignEnd.TopUpUnknown ->
        warning(R.string.dashpay_sign_top_up_unknown_title, R.string.dashpay_sign_top_up_unknown_message)
    is SignEnd.Rejected -> EndText(
        R.drawable.ic_error,
        stringResource(R.string.dashpay_sign_rejected_title),
        stringResource(R.string.dashpay_sign_rejected_message, end.reason)
    )
    SignEnd.Expired -> refused(R.string.dashpay_sign_expired_message)
    SignEnd.TooFarAhead -> refused(R.string.dashpay_sign_clock_message)
    is SignEnd.WrongNetwork -> EndText(
        R.drawable.ic_warning_yellow_circle,
        stringResource(R.string.dashpay_sign_refused_title),
        stringResource(
            R.string.dashpay_sign_network_message,
            stringResource(networkName(end.requested)),
            stringResource(networkName(end.wallet))
        )
    )
    SignEnd.Invalid -> refused(R.string.dashpay_sign_invalid_message)
    SignEnd.Unsupported -> refused(R.string.dashpay_sign_unsupported_message)
    is SignEnd.OtherIdentity -> {
        val name = end.shownName
        EndText(
            R.drawable.ic_warning_yellow_circle,
            stringResource(R.string.dashpay_sign_other_identity_title, name),
            stringResource(R.string.dashpay_sign_other_identity_message, name)
        )
    }
    is SignEnd.NotHeld -> EndText(
        R.drawable.ic_warning_yellow_circle,
        stringResource(R.string.dashpay_sign_not_held_title, truncateMiddle(end.requestedId)),
        stringResource(R.string.dashpay_sign_not_held_message)
    )
    SignEnd.NoEligibleKey -> refused(R.string.dashpay_sign_no_key_message, canRetry = true)
    SignEnd.SigningFailed -> refused(R.string.dashpay_sign_signing_failed_message, canRetry = true)
    SignEnd.Unavailable ->
        warning(R.string.dashpay_sign_unavailable_title, R.string.dashpay_sign_unavailable_message, canRetry = true)
    SignEnd.RecordsUnavailable ->
        warning(R.string.dashpay_sign_unavailable_title, R.string.dashpay_sign_records_message, canRetry = true)
}

private val SignEnd.OtherIdentity.shownName: String
    get() = shownName(requestedName, requestedId)

private fun shownName(name: String?, id: String): String = name?.let(::safeText) ?: truncateMiddle(id)

@Composable
private fun success(@StringRes title: Int, @StringRes message: Int) =
    EndText(R.drawable.ic_success_green, stringResource(title), stringResource(message))

@Composable
private fun warning(@StringRes title: Int, @StringRes message: Int, canRetry: Boolean = false) =
    EndText(R.drawable.ic_warning_yellow_circle, stringResource(title), stringResource(message), canRetry)

@Composable
private fun refused(@StringRes message: Int, canRetry: Boolean = false) =
    warning(R.string.dashpay_sign_refused_title, message, canRetry)

@StringRes
private fun networkName(network: DashConnectNetwork): Int = when (network) {
    DashConnectNetwork.MAINNET -> R.string.dashpay_sign_mainnet
    DashConnectNetwork.TESTNET -> R.string.dashpay_sign_testnet
    DashConnectNetwork.DEVNET -> R.string.dashpay_sign_devnet
}

private class EndButton(
    val text: String,
    val onClick: () -> Unit,
    val isEnabled: Boolean = true,
    val isLoading: Boolean = false
)

@Composable
private fun EndContent(
    state: SignRequestUIState,
    end: SignEnd,
    actions: SignSheetActions
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val isResuming = state.isResuming
    // Nothing to report to the app until the request could be judged.
    val returnHost = state.returnHost.takeIf { end.status != null }
    val lowBalance = end as? SignEnd.NotEnoughCredits
    // A request that went through has used what was paid in for it, and a pending one may have.
    val keepsTopUp = state.isToppedUp && end.status != SignStatus.OK && end.status != SignStatus.PENDING
    // A long website name in large text must not push the buttons off the screen or hide the message.
    val maxButtonsHeight = maxHeight * MAX_BUTTONS_SHARE
    val text = endText(end)
    Column {
        Column(
            Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .nestedScroll(rememberNestedScrollInteropConnection())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 40.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
        ) {
            when {
                end is SignEnd.WrongIdentity -> WrongIdentityText(end, returnHost)
                text != null -> CenteredText(text, keepsTopUp, warnsOfReturn = returnHost != null)
            }
            lowBalance?.topUp?.let { offer ->
                Box(Modifier.padding(bottom = 12.dp)) {
                    TopUpCard(offer, lowBalance.source, !isResuming, actions.onSelectSource)
                }
            }
            NoteText(state.note, Modifier.padding(bottom = 12.dp))
        }
        // While a stored request is checked again there is no answer to act on or to report yet.
        val buttons = buildList {
            if (lowBalance?.source != null) {
                add(EndButton(stringResource(R.string.dashpay_sign_top_up_send), actions.onApprove, !isResuming))
            }
            if (end is SignEnd.OtherIdentity) {
                add(
                    EndButton(
                        stringResource(R.string.dashpay_sign_switch_to, end.shownName),
                        actions.onSwitchIdentity,
                        !isResuming
                    )
                )
            }
            if (text?.canRetry == true) {
                add(EndButton(stringResource(text.retryText), actions.onRetry, !isResuming, isLoading = isResuming))
            }
            if (returnHost != null) {
                val label = stringResource(R.string.dashpay_sign_return_to, returnHost)
                add(EndButton(label, actions.onReturn, !isResuming))
            }
            val staysInWallet = end is SignEnd.WrongIdentity && returnHost != null
            val closeText = if (staysInWallet) R.string.dashpay_sign_stay_in_wallet else R.string.button_close
            if (size < MAX_END_BUTTONS) add(EndButton(stringResource(closeText), actions.onClose))
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxButtonsHeight)
                .nestedScroll(rememberNestedScrollInteropConnection())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 40.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            buttons.forEachIndexed { index, button ->
                DashButton(
                    text = button.text,
                    style = if (index == 0) Style.FilledBlue else Style.TintedGray,
                    size = Size.Large,
                    isEnabled = button.isEnabled,
                    isLoading = button.isLoading,
                    growsWithText = true,
                    onClick = button.onClick
                )
            }
        }
    }
}

@Composable
private fun CenteredText(text: EndText, saysToppedUp: Boolean, warnsOfReturn: Boolean) = Column(
    Modifier.fillMaxWidth().padding(top = 40.dp, bottom = 20.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(12.dp)
) {
    val colors = LocalDashColors.current
    Image(painterResource(text.icon), contentDescription = null, modifier = Modifier.padding(bottom = 8.dp).size(48.dp))
    Text(
        text.title,
        style = MyTheme.Typography.HeadlineSmallBold,
        color = colors.textPrimary,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { heading() }
    )
    Text(
        text.message,
        style = MyTheme.Typography.BodyMedium,
        color = colors.textSecondary,
        textAlign = TextAlign.Center
    )
    if (saysToppedUp) {
        Text(
            stringResource(R.string.dashpay_sign_topped_up),
            style = MyTheme.Typography.BodyMedium,
            color = colors.textSecondary,
            textAlign = TextAlign.Center
        )
    }
    if (warnsOfReturn) {
        Text(
            stringResource(R.string.dash_connect_return_warning),
            style = MyTheme.Typography.Footnote,
            color = colors.textTertiary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

/** Figma "Bottom sheet Another identity" (40871:9165). */
@Composable
private fun WrongIdentityText(end: SignEnd.WrongIdentity, returnHost: String?) = Column(
    Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 30.dp)
) {
    val colors = LocalDashColors.current
    val requested = shownName(end.requestedName, end.requestedId)
    val active = shownName(end.activeName, end.activeId)
    val message = when {
        returnHost == null -> withBoldNames(
            stringResource(R.string.dashpay_sign_identity_scanned_message),
            Bold(requested),
            Bold(active)
        )
        else -> withBoldNames(
            stringResource(R.string.dashpay_sign_identity_message),
            returnHost,
            Bold(requested),
            Bold(active)
        )
    }
    Image(
        painterResource(R.drawable.ic_warning_yellow_rounded),
        contentDescription = null,
        modifier = Modifier.padding(20.dp).size(90.dp)
    )
    Text(
        stringResource(R.string.dashpay_sign_identity_title),
        style = MyTheme.Typography.HeadlineMediumBold,
        color = colors.textPrimary,
        modifier = Modifier.padding(top = 20.dp).semantics { heading() }
    )
    Text(
        message,
        style = MyTheme.Typography.BodyLarge,
        color = colors.textPrimary,
        modifier = Modifier.padding(top = 4.dp)
    )
}

private class Bold(val text: String)

/** Puts [args] in the places `%1$s`, `%2$s`… of [template], which a formatted string can't do with a style. */
private fun withBoldNames(template: String, vararg args: Any): AnnotatedString = buildAnnotatedString {
    var end = 0
    PLACEHOLDER.findAll(template).forEach { place ->
        append(template, end, place.range.first)
        when (val arg = args[place.groupValues[1].toInt() - 1]) {
            is Bold -> withStyle(MyTheme.Typography.BodyLargeSemibold.toSpanStyle()) { append(arg.text) }
            else -> append(arg.toString())
        }
        end = place.range.last + 1
    }
    append(template, end, template.length)
}

private val PLACEHOLDER = Regex("%(\\d)\\\$s")

private const val MAX_BUTTONS_SHARE = 0.6f

/** The sheet also has a close button of its own, in the corner. */
private const val MAX_END_BUTTONS = 3

private val previewReview = listOf<SignEffect>(
    SignEffect.CreditTransfer(BigInteger("50000000000"), "5DbLwAxEWR695MsqP4KybNQD5n7CUDWydJYNg63FzUo8")
).let { effects ->
    SignReviewState(
        summary = SignSummary(effects, emptyList(), feeIncreasePercent = 0, cost = signCost(effects, 100, 0)),
        identityId = "2GbdAouQuca93htg2Vd1baGfTvD5rrHYH9grazrk1s65",
        username = "john.doe",
        key = ReviewedKey(3, KeyPurpose.TRANSFER, SecurityLevel.CRITICAL),
        claimedAppId = "64VKCEsdQnHvaKxVobZ2x4u93JJzuWi1SSDFdsCbVR9s",
        expiresAt = 1_798_761_600,
        minutesLeft = 54,
        claimedHost = "yap.pr"
    )
}

@Preview(name = "Review", showBackground = true)
@Preview(name = "Review dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SignReviewPreview() = DashWalletTheme {
    SignRequestSheet(
        SignRequestUIState(review = previewReview, returnHost = "yap.pr"),
        SignSheetActions(),
        Modifier.heightIn(max = 800.dp)
    )
}

@Preview(name = "Pending", showBackground = true)
@Preview(name = "Pending dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SignPendingPreview() = DashWalletTheme {
    SignRequestSheet(SignRequestUIState(end = SignEnd.Pending, returnHost = "yap.pr"), SignSheetActions())
}
