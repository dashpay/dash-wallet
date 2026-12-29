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

package de.schildbach.wallet.ui.dashpay.user

import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.data.NotificationItem
import de.schildbach.wallet.data.NotificationItemContact
import de.schildbach.wallet.data.NotificationItemPayment
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.livedata.Resource
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.ui.compose_views.ProfileAvatar
import de.schildbach.wallet.ui.dashpay.widget.ContactRequestPaneCompose
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceGate
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceOpening
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceSheet
import de.schildbach.wallet.ui.payments.send.ExternalSendFragment
import de.schildbach.wallet.ui.payments.username.UsernamePayAmountFragment
import de.schildbach.wallet.ui.send.SendCoinsActivity
import de.schildbach.wallet.ui.transactions.TransactionDetailsDialogFragment
import de.schildbach.wallet_test.R
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.NavBarClose
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.dialogs.ComposeBottomSheet
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

@AndroidEntryPoint
class DashPayUserBottomSheet : ComposeBottomSheet() {

    companion object {
        const val REQUEST_KEY = "DashPayUserBottomSheet_request"
        const val KEY_CHANGED = "changed"

        private const val ARG_USERNAME_SEARCH_RESULT = "arg_username_search_result"
        private const val ARG_DASHPAY_PROFILE = "arg_dashpay_profile"
        private const val ARG_SHOW_CONTACT_HISTORY_DISCLAIMER = "arg_show_contact_history_disclaimer"

        fun newInstance(
            usernameSearchResult: UsernameSearchResult,
            showContactHistoryDisclaimer: Boolean = false
        ): DashPayUserBottomSheet {
            return DashPayUserBottomSheet().apply {
                arguments = bundleOf(
                    ARG_USERNAME_SEARCH_RESULT to usernameSearchResult,
                    ARG_SHOW_CONTACT_HISTORY_DISCLAIMER to showContactHistoryDisclaimer
                )
            }
        }

        fun newInstance(dashPayProfile: DashPayProfile): DashPayUserBottomSheet {
            return DashPayUserBottomSheet().apply {
                arguments = bundleOf(
                    ARG_DASHPAY_PROFILE to dashPayProfile,
                    ARG_SHOW_CONTACT_HISTORY_DISCLAIMER to false
                )
            }
        }
    }

    override val backgroundStyle: Int = R.style.PrimaryBackground

    @Inject lateinit var contactPayChoiceGate: ContactPayChoiceGate
    private val payChoiceOpening = ContactPayChoiceOpening()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Pay's Core / Shielded choice (MO-1244), shown over this sheet on its child FragmentManager.
        childFragmentManager.setFragmentResultListener(
            ContactPayChoiceSheet.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val contactUserId = bundle.getString(ContactPayChoiceSheet.KEY_CONTACT_USER_ID)
            when (bundle.getString(ContactPayChoiceSheet.KEY_CHOICE)) {
                ContactPayChoiceSheet.CHOICE_CORE -> if (!contactUserId.isNullOrEmpty()) {
                    startPayActivity(contactUserId, bundle.getString(ContactPayChoiceSheet.KEY_CONTACT_USERNAME))
                }
                ContactPayChoiceSheet.CHOICE_SHIELDED -> ContactPayChoiceSheet.shieldedRecipientOf(bundle)?.let {
                    // As Core's startPayActivity: through MainActivity's nav_home, whichever screen showed this sheet.
                    UsernamePayAmountFragment.open(requireActivity(), it)
                    dismiss()
                }
            }
        }
    }

    // Auto-expand is a one-shot decision; once we've expanded for content fit, leave the
    // sheet alone so a user-initiated drag isn't overridden by later state updates. Backed
    // by Compose state so the content layout can switch to a height-filling, scrollable
    // activity list when expanded.
    private var hasAutoExpanded by mutableStateOf(false)

    private fun resolveInitialUserData(args: Bundle?): UsernameSearchResult? {
        if (args == null) return null
        BundleCompat.getParcelable(args, ARG_USERNAME_SEARCH_RESULT, UsernameSearchResult::class.java)
            ?.let { return it }
        BundleCompat.getParcelable(args, ARG_DASHPAY_PROFILE, DashPayProfile::class.java)?.let { profile ->
            return UsernameSearchResult(profile.username, profile, null, null)
        }
        return null
    }

    @Composable
    override fun Content() {
        val viewModel: DashPayUserBottomSheetViewModel = hiltViewModel()
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val initialUserData = remember { resolveInitialUserData(arguments) }

        LaunchedEffect(Unit) {
            initialUserData?.let { viewModel.initUserData(it) }
        }

        LaunchedEffect(state.userData?.type, state.notifications.size) {
            applyAutoExpandIfNeeded(state.userData?.type, state.notifications.size)
        }

        // The contact request / accept operation only completes asynchronously; notify the host
        // (so it refreshes its contact list) once the operation actually succeeds, not when it is
        // merely enqueued.
        LaunchedEffect(state.sendContactRequestState?.status) {
            if (state.sendContactRequestState?.status == Status.SUCCESS) {
                notifyContactChange()
            }
        }

        DashPayUserContent(
            state = state,
            isFullScreen = hasAutoExpanded,
            onCloseClick = { dismiss() },
            onSendOrAcceptClick = {
                lifecycleScope.launch {
                    handleCreditCheckAndSend(viewModel)
                }
            },
            onIgnoreClick = { /* Ignore is disabled until the backend flow exists; see RequestReceivedCard. */ },
            onPayClick = {
                state.userData?.let { userData -> onPay(userData) }
            },
            onNotificationClick = { item ->
                // txId resolves from the dashj tx when present and from the display-cache rowId
                // otherwise, so an SDK-only payment row opens its details like any other.
                if (item is NotificationItemPayment) {
                    // A shielded payment (a private payment to this user) has no txid: it
                    // opens its Platform activity detail, as its History row does.
                    TransactionDetailsDialogFragment.newInstance(item.txId, item.activityRowId)
                        .show(parentFragmentManager, null)
                }
            },
            onFilterSelected = viewModel::setFilter,
            isSentTransaction = viewModel::isSentTransaction,
            transactionValue = viewModel::getTransactionValue,
            onSheetDraggableChanged = ::setSheetDraggable
        )
    }

    private fun notifyContactChange() {
        setFragmentResult(REQUEST_KEY, bundleOf(KEY_CHANGED to true))
    }

    // The activity list is a Compose LazyColumn nested inside a Material BottomSheetDialog.
    // BottomSheetBehavior's drag and the list's scroll both want vertical gestures, so we let the
    // list own them while it has content above (drag locked) and only re-enable the sheet drag
    // (so a downward swipe collapses/dismisses) once the list is scrolled to its very top.
    private fun setSheetDraggable(draggable: Boolean) {
        val sheet = (dialog as? BottomSheetDialog)
            ?.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            ?: return
        BottomSheetBehavior.from(sheet).isDraggable = draggable
    }

    private fun applyAutoExpandIfNeeded(
        type: UsernameSearchResult.Type?,
        notificationCount: Int
    ) {
        if (hasAutoExpanded) return
        val shouldExpand = when (type) {
            UsernameSearchResult.Type.CONTACT_ESTABLISHED -> notificationCount > 3
            UsernameSearchResult.Type.REQUEST_RECEIVED -> notificationCount > 2
            else -> false
        }
        if (!shouldExpand) return

        val sheet = (dialog as? BottomSheetDialog)
            ?.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            ?: return
        val marginTop = resources.getDimensionPixelSize(R.dimen.offset_dialog_margin_top)

        sheet.layoutParams = (sheet.layoutParams as CoordinatorLayout.LayoutParams).apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
        BottomSheetBehavior.from(sheet).apply {
            expandedOffset = marginTop
            state = BottomSheetBehavior.STATE_EXPANDED
        }
        (sheet.parent as? CoordinatorLayout)?.parent?.requestLayout()
        hasAutoExpanded = true
    }

    private suspend fun handleCreditCheckAndSend(viewModel: DashPayUserBottomSheetViewModel) {
        val activity = requireActivity()
        val outcome = viewModel.checkCreditsAndSend()
        when (outcome) {
            DashPayUserBottomSheetViewModel.CreditCheckOutcome.ShowError -> {
                AdaptiveDialog.create(
                    R.drawable.ic_warning_yellow_circle,
                    getString(R.string.platform_credits_error),
                    getString(R.string.platform_communication_error),
                    getString(R.string.button_ok)
                ).showAsync(activity)
                viewModel.resetCreditCheck()
            }
            DashPayUserBottomSheetViewModel.CreditCheckOutcome.ShowWarningEmpty,
            DashPayUserBottomSheetViewModel.CreditCheckOutcome.ShowWarningLow -> {
                val isEmpty = outcome == DashPayUserBottomSheetViewModel.CreditCheckOutcome.ShowWarningEmpty
                val answer = AdaptiveDialog.create(
                    R.drawable.ic_warning_yellow_circle,
                    if (isEmpty) getString(R.string.credit_balance_empty_warning_title)
                    else getString(R.string.credit_balance_low_warning_title),
                    if (isEmpty) getString(R.string.credit_balance_empty_warning_message)
                    else getString(R.string.credit_balance_low_warning_message),
                    getString(R.string.credit_balance_button_maybe_later),
                    getString(R.string.credit_balance_button_buy)
                ).showAsync(activity)
                if (answer == true) {
                    SendCoinsActivity.startBuyCredits(activity)
                } else if (!isEmpty) {
                    // notifyContactChange() fires from the SUCCESS observer once the op completes.
                    viewModel.sendContactRequest()
                }
                viewModel.resetCreditCheck()
            }
            DashPayUserBottomSheetViewModel.CreditCheckOutcome.Proceed -> {
                // notifyContactChange() fires from the SUCCESS observer once the op completes.
                viewModel.sendContactRequest()
                viewModel.resetCreditCheck()
            }
        }
    }

    /**
     * Pay: with the shielded runtime on, the Core / Shielded choice first (MO-1244); otherwise
     * (or when the flag cannot be read) Core straight away, as before.
     */
    private fun onPay(userData: UsernameSearchResult) {
        val profile = userData.dashPayProfile
        // Claimed before suspending: a second tap while the gate is read does nothing.
        if (!payChoiceOpening.tryClaim()) return
        viewLifecycleOwner.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (contactPayChoiceGate.isEnabled()) {
                    ContactPayChoiceSheet.show(childFragmentManager, profile)
                } else if (userData.requestReceived) {
                    // Core only ever pays someone whose request the wallet holds (MO-1245).
                    startPayActivity(profile.userId, profile.username)
                }
            } finally {
                payChoiceOpening.release()
            }
        }
    }

    /**
     * Pay this contact in External Send (from Core, at their contact address), wherever the
     * sheet is shown: MainActivity hosts that screen, and brings it up over its current page.
     */
    private fun startPayActivity(contactUserId: String, username: String?) {
        val activity = requireActivity()
        startActivity(
            MainActivity.createIntent(
                activity,
                R.id.externalSendFragment,
                ExternalSendFragment.contactArgs(contactUserId, username)
            )
        )
        dismiss()
    }
}

@Composable
private fun DashPayUserContent(
    state: DashPayUserBottomSheetUIState,
    isFullScreen: Boolean,
    onCloseClick: () -> Unit,
    onSendOrAcceptClick: () -> Unit,
    onIgnoreClick: () -> Unit,
    onPayClick: () -> Unit,
    onNotificationClick: (NotificationItem) -> Unit,
    onFilterSelected: (NotificationFilter) -> Unit = {},
    isSentTransaction: (Transaction) -> Boolean = { false },
    transactionValue: (Transaction) -> Coin = { Coin.ZERO },
    onSheetDraggableChanged: (Boolean) -> Unit = {}
) {
    val userData = state.userData
    val colors = LocalDashColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // Only fill height when the sheet has been auto-expanded to MATCH_PARENT;
            // otherwise the wrap_content sheet would balloon to full height for every contact.
            .then(if (isFullScreen) Modifier.fillMaxHeight() else Modifier)
            .background(colors.backgroundPrimary)
    ) {
        NavBarClose(onCloseClick = onCloseClick)

        if (userData != null) {
            UserInfoCard(
                profile = userData.dashPayProfile,
                userData = userData,
                state = state,
                onSendOrAcceptClick = onSendOrAcceptClick,
                onPayClick = onPayClick
            )

            if (userData.type == UsernameSearchResult.Type.REQUEST_RECEIVED) {
                RequestReceivedCard(
                    username = userData.dashPayProfile.displayName.ifEmpty { userData.dashPayProfile.username },
                    isLoading = state.sendContactRequestState?.status == Status.LOADING,
                    isNetworkError = state.networkError,
                    onIgnoreClick = onIgnoreClick,
                    onAcceptClick = onSendOrAcceptClick
                )
            }
        }

        // Show the Activity section whenever we have notifications OR a non-default filter is
        // active — otherwise selecting "Sent" with no sent items would hide the section and
        // strand the dropdown.
        if (state.notifications.isNotEmpty() || state.filter != NotificationFilter.ALL) {
            ActivitySection(
                notifications = state.notifications,
                activeFilter = state.filter,
                isFullScreen = isFullScreen,
                onFilterSelected = onFilterSelected,
                onNotificationClick = onNotificationClick,
                isSentTransaction = isSentTransaction,
                transactionValue = transactionValue,
                onSheetDraggableChanged = onSheetDraggableChanged
            )
        }

        if (!isFullScreen) {
            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun UserInfoCard(
    profile: DashPayProfile,
    userData: UsernameSearchResult,
    state: DashPayUserBottomSheetUIState,
    onSendOrAcceptClick: () -> Unit,
    onPayClick: () -> Unit
) {
    val colors = LocalDashColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(colors.backgroundSecondary)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ProfileAvatar(
                    avatarUrl = profile.avatarUrl,
                    username = profile.username,
                    modifier = Modifier.size(60.dp),
                    avatarHash = profile.avatarHash
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.username,
                        style = MyTheme.Typography.TitleMediumMedium,
                        color = colors.textPrimary
                    )
                    if (profile.displayName.isNotEmpty()) {
                        Text(
                            text = profile.displayName,
                            style = MyTheme.Typography.LabelMedium,
                            color = colors.textTertiary
                        )
                    }
                }
            }
            if (profile.publicMessage.isNotEmpty()) {
                Text(
                    text = profile.publicMessage,
                    style = MyTheme.Typography.TitleSmall,
                    color = colors.textPrimary
                )
            }
        }

        ContactRequestPaneCompose(
            userData = userData,
            sendContactRequestState = state.sendContactRequestState,
            isNetworkError = state.networkError,
            onSendOrAcceptClick = onSendOrAcceptClick,
            onPayClick = onPayClick,
            modifier = Modifier.fillMaxWidth(),
            showShieldedPay = !userData.requestReceived && showsPay(userData, state.shieldedAddressRead),
            canSendContactRequest = state.hasIdentity
        )
    }
}

@Composable
private fun RequestReceivedCard(
    username: String,
    isLoading: Boolean,
    isNetworkError: Boolean,
    onIgnoreClick: () -> Unit,
    onAcceptClick: () -> Unit
) {
    val colors = LocalDashColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(colors.backgroundSecondary)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = stringResource(R.string.contact_request_received_card_title, username),
                style = MyTheme.Typography.TitleMediumMedium,
                color = colors.textPrimary
            )
            Text(
                text = stringResource(R.string.contact_request_received_card_message, username),
                style = MyTheme.Typography.TitleSmall,
                color = colors.textSecondary
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // "Ignore" has no backend flow yet (the legacy activity only showed a "not implemented"
            // toast), so keep the button visible per the design but disabled rather than exposing a
            // silent no-op.
            DashButton(
                modifier = Modifier.weight(1f),
                text = stringResource(R.string.contact_request_ignore),
                style = Style.TintedGray,
                isEnabled = false,
                onClick = onIgnoreClick
            )
            DashButton(
                modifier = Modifier.weight(1f),
                text = stringResource(R.string.contact_request_accept),
                style = Style.FilledGreen,
                isEnabled = !isNetworkError,
                isLoading = isLoading,
                onClick = onAcceptClick
            )
        }
    }
}

@Composable
private fun ColumnScope.ActivitySection(
    notifications: List<NotificationItem>,
    activeFilter: NotificationFilter,
    isFullScreen: Boolean,
    onFilterSelected: (NotificationFilter) -> Unit,
    onNotificationClick: (NotificationItem) -> Unit,
    isSentTransaction: (Transaction) -> Boolean,
    transactionValue: (Transaction) -> Coin,
    onSheetDraggableChanged: (Boolean) -> Unit = {}
) {
    val colors = LocalDashColors.current
    // In full-screen mode, the section claims all remaining vertical space so the inner
    // list can scroll inside it. In wrap_content mode, the section measures to its content
    // and the LazyColumn is capped so it stays scrollable rather than ballooning the sheet.
    val sectionModifier = if (isFullScreen) {
        Modifier
            .fillMaxWidth()
            .weight(1f, fill = true)
            .padding(horizontal = 20.dp, vertical = 10.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp)
    }
    Column(
        modifier = sectionModifier,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.notifications_profile_activity),
                style = MyTheme.Typography.LabelLarge,
                color = colors.textSecondary
            )
            FilterButton(
                activeFilter = activeFilter,
                onFilterSelected = onFilterSelected
            )
        }
        // Group the (already date-sorted) notifications by calendar day; each day renders as its
        // own rounded card with a header (date label on the left, weekday on the right).
        val groups = remember(notifications) { groupNotificationsByDay(notifications) }
        val listModifier = if (isFullScreen) {
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = true)
        } else {
            Modifier
                .fillMaxWidth()
                .heightIn(max = 500.dp)
        }
        // Let the list own vertical gestures while it has content scrolled above the top, and only
        // hand the sheet back its drag (so a downward swipe can collapse/dismiss) once the list is
        // resting at its very top. This avoids the sheet and the LazyColumn fighting over the drag.
        val listState = rememberLazyListState()
        val listAtTop by remember {
            derivedStateOf {
                listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            }
        }
        LaunchedEffect(listAtTop) {
            onSheetDraggableChanged(listAtTop)
        }
        DisposableEffect(Unit) {
            onDispose { onSheetDraggableChanged(true) }
        }
        LazyColumn(
            state = listState,
            modifier = listModifier,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(groups, key = { it.date.toString() }) { group ->
                DayGroupCard(
                    group = group,
                    isSentTransaction = isSentTransaction,
                    transactionValue = transactionValue,
                    onNotificationClick = onNotificationClick
                )
            }
        }
    }
}

// A day's worth of activity items, used to render grouped, date-headed cards. A null [date]
// groups the payments whose date is unknown (a shielded payment History shows as "Date unknown").
private data class NotificationDayGroup(
    val date: LocalDate?,
    val items: List<NotificationItem>
)

/** Whether [item]'s date is unknown: a shielded payment whose History row is undated. */
private fun isUndated(item: NotificationItem): Boolean =
    item is NotificationItemPayment && item.activityRowId != null && item.getDate() <= 0

// groupBy preserves the encounter order of both keys and values, so an input that is already
// sorted newest-first stays newest-first; the trailing sort is a defensive no-op (unknown last).
private fun groupNotificationsByDay(items: List<NotificationItem>): List<NotificationDayGroup> {
    val zone = ZoneId.systemDefault()
    return items
        .groupBy { if (isUndated(it)) null else Instant.ofEpochMilli(it.getDate()).atZone(zone).toLocalDate() }
        .map { (date, dayItems) -> NotificationDayGroup(date, dayItems) }
        .sortedWith(compareByDescending(nullsFirst()) { it.date })
}

/** "Today", "Yesterday", or a locale-ordered date ("2 May" / "May 2"), with the year when not current. */
@Composable
private fun dayLabel(date: LocalDate): String {
    val now = LocalDate.now()
    return when {
        date == now -> stringResource(R.string.today)
        date == now.minusDays(1) -> stringResource(R.string.yesterday)
        else -> {
            val locale = Locale.getDefault()
            val skeleton = if (date.year == now.year) "MMMMd" else "yMMMMd"
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
            DateTimeFormatter.ofPattern(pattern, locale).format(date)
        }
    }
}

@Composable
private fun DayGroupCard(
    group: NotificationDayGroup,
    isSentTransaction: (Transaction) -> Boolean,
    transactionValue: (Transaction) -> Coin,
    onNotificationClick: (NotificationItem) -> Unit
) {
    val colors = LocalDashColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.backgroundSecondary)
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val date = group.date
            Text(
                text = if (date != null) dayLabel(date) else stringResource(R.string.transaction_date_unknown),
                style = MyTheme.Typography.FootnoteMedium,
                color = colors.textPrimary
            )
            if (date != null) {
                Text(
                    text = DateTimeFormatter.ofPattern("EEEE", Locale.getDefault()).format(date),
                    style = MyTheme.Typography.Footnote,
                    color = colors.textSecondary
                )
            }
        }
        group.items.forEach { item ->
            NotificationRow(
                item = item,
                isSentTransaction = isSentTransaction,
                transactionValue = transactionValue,
                onClick = { onNotificationClick(item) }
            )
        }
    }
}

@Composable
private fun FilterButton(
    activeFilter: NotificationFilter,
    onFilterSelected: (NotificationFilter) -> Unit
) {
    val colors = LocalDashColors.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(11.dp))
                .clickable { expanded = true }
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_filter_icon),
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                tint = colors.textPrimary
            )
            Text(
                text = stringResource(R.string.activity_buy_and_sell_dash_filter),
                style = MyTheme.Typography.FootnoteMedium,
                color = colors.textPrimary
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(colors.backgroundSecondary)
        ) {
            FilterMenuItem(R.string.all_transactions, NotificationFilter.ALL, activeFilter) {
                onFilterSelected(it); expanded = false
            }
            FilterMenuItem(R.string.received_transactions, NotificationFilter.RECEIVED, activeFilter) {
                onFilterSelected(it); expanded = false
            }
            FilterMenuItem(R.string.sent_transactions, NotificationFilter.SENT, activeFilter) {
                onFilterSelected(it); expanded = false
            }
        }
    }
}

@Composable
private fun FilterMenuItem(
    labelRes: Int,
    value: NotificationFilter,
    active: NotificationFilter,
    onClick: (NotificationFilter) -> Unit
) {
    val colors = LocalDashColors.current
    DropdownMenuItem(
        text = {
            Text(
                text = stringResource(labelRes),
                style = MyTheme.Typography.BodyMedium,
                color = if (value == active) colors.dashBlue else colors.textPrimary
            )
        },
        trailingIcon = if (value == active) {
            {
                Icon(
                    painter = painterResource(R.drawable.ic_checkmark_blue),
                    contentDescription = null,
                    tint = colors.dashBlue,
                    modifier = Modifier.size(18.dp)
                )
            }
        } else null,
        onClick = { onClick(value) }
    )
}

@Composable
private fun NotificationRow(
    item: NotificationItem,
    isSentTransaction: (Transaction) -> Boolean,
    transactionValue: (Transaction) -> Coin,
    onClick: () -> Unit
) {
    val colors = LocalDashColors.current
    // The day is conveyed by the group header; rows show only the time of day (e.g. "9:40 AM"),
    // localized and honoring the system 12/24-hour setting.
    val context = LocalContext.current
    val timeText = if (isUndated(item)) "" else DateUtils.formatDateTime(context, item.getDate(), DateUtils.FORMAT_SHOW_TIME)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (item) {
            is NotificationItemContact -> {
                val profile = item.usernameSearchResult.dashPayProfile
                val type = item.usernameSearchResult.type
                // Sent (blue) when we initiated the event; received (green) when the counterparty did.
                // For CONTACT_ESTABLISHED, the newer request reflects who acted last: if our
                // acceptance is newer we sent it (blue); if their acceptance is newer we received it
                // (green). The paired invitation-marker row carries the opposite direction, so an
                // established contact always shows one of each.
                val iconRes = when (type) {
                    UsernameSearchResult.Type.REQUEST_SENT -> R.drawable.ic_notification_contact_sent
                    UsernameSearchResult.Type.REQUEST_RECEIVED -> R.drawable.ic_notification_contact_received
                    UsernameSearchResult.Type.CONTACT_ESTABLISHED -> {
                        val result = item.usernameSearchResult
                        val weAccepted = (result.toContactRequest?.timestamp ?: 0L) >
                                         (result.fromContactRequest?.timestamp ?: 0L)
                        if (weAccepted) R.drawable.ic_notification_contact_sent
                        else R.drawable.ic_notification_contact_received
                    }
                    else -> R.drawable.ic_notification_contact_received
                }
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = Color.Unspecified,
                    modifier = Modifier.size(30.dp)
                )
                val name = profile.displayName.ifEmpty { profile.username }
                val title = when (type) {
                    UsernameSearchResult.Type.REQUEST_RECEIVED ->
                        stringResource(R.string.contact_request_row_received, name)
                    UsernameSearchResult.Type.REQUEST_SENT ->
                        stringResource(R.string.contact_request_row_sent)
                    UsernameSearchResult.Type.CONTACT_ESTABLISHED -> {
                        // Direction follows toNotificationItems(): toContactRequest newer than
                        // fromContactRequest means we accepted their earlier request.
                        val result = item.usernameSearchResult
                        val incoming = (result.toContactRequest?.timestamp ?: 0L) >
                                       (result.fromContactRequest?.timestamp ?: 0L)
                        if (incoming) {
                            stringResource(R.string.contact_request_row_established_incoming, name)
                        } else {
                            stringResource(R.string.contact_request_row_established_outgoing, name)
                        }
                    }
                    else -> name
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MyTheme.Typography.TitleSmallMedium,
                        color = colors.textPrimary
                    )
                    Text(
                        text = timeText,
                        style = MyTheme.Typography.BodyMedium,
                        color = colors.textSecondary
                    )
                }
            }
            is NotificationItemPayment -> {
                val tx = item.tx
                // The display-cache row is authoritative post-cutover: dashj mis-reads an
                // SDK-authored send, and for a received contact payment there is no dashj tx at all.
                val corrected = item.correctedDisplay
                val sent = when {
                    corrected != null -> corrected.valueSatoshis < 0
                    tx != null -> isSentTransaction(tx)
                    else -> false
                }
                val iconRes = if (sent) R.drawable.ic_transaction_sent else R.drawable.ic_transaction_received
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color.Unspecified,
                    modifier = Modifier.size(30.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(
                            if (sent) R.string.transaction_row_status_sent
                            else R.string.transaction_row_status_received
                        ),
                        style = MyTheme.Typography.TitleSmallMedium,
                        color = colors.textPrimary
                    )
                    // A shielded payment also shows its History state ("Pending", "Failed", …),
                    // as its History row does; a confirmed one has none.
                    val state = corrected?.statusText?.takeIf { item.activityRowId != null && it.isNotEmpty() }
                    Text(
                        text = listOfNotNull(timeText.ifEmpty { null }, state).joinToString(" · "),
                        style = MyTheme.Typography.BodyMedium,
                        color = colors.textSecondary
                    )
                }
                // Use the wallet-net value (same basis as the sent/received classification) rather
                // than a single output, which on a sent tx would show change or one recipient leg.
                val amount = when {
                    corrected != null -> Coin.valueOf(corrected.valueSatoshis).toFriendlyString()
                    tx != null -> try {
                        transactionValue(tx).toFriendlyString()
                    } catch (_: Exception) { "" }
                    else -> ""
                }
                if (amount.isNotEmpty()) {
                    Text(
                        text = amount,
                        style = MyTheme.Typography.TitleSmallMedium,
                        color = colors.textPrimary
                    )
                }
            }
            else -> {
                Text(
                    text = item.getId(),
                    style = MyTheme.Typography.BodyMedium,
                    color = colors.textSecondary
                )
            }
        }
    }
}

// ── Previews ───────────────────────────────────────────────────────────────

private fun previewProfile() = DashPayProfile(
    userId = "preview-user-id",
    username = "johndoe",
    displayName = "John Doe",
    publicMessage = "I am a multi-disciplinary maker of useful, curious and beautiful things.",
    avatarUrl = "",
    avatarHash = null,
    avatarFingerprint = null,
    createdAt = 0L,
    updatedAt = 0L
)

private fun previewContactRequest(
    userId: String,
    toUserId: String,
    timestamp: Long = System.currentTimeMillis() - 60_000L
) = DashPayContactRequest(
    userId = userId,
    toUserId = toUserId,
    accountReference = 0,
    encryptedPublicKey = ByteArray(0),
    senderKeyIndex = 0,
    recipientKeyIndex = 0,
    timestamp = timestamp,
    encryptedAccountLabel = null,
    autoAcceptProof = null
)

private fun previewUserData(type: UsernameSearchResult.Type): UsernameSearchResult {
    val profile = previewProfile()
    val me = "preview-self-id"
    val them = profile.userId
    return when (type) {
        UsernameSearchResult.Type.NO_RELATIONSHIP ->
            UsernameSearchResult(profile.username, profile, null, null)
        UsernameSearchResult.Type.REQUEST_SENT ->
            UsernameSearchResult(profile.username, profile, previewContactRequest(me, them), null)
        UsernameSearchResult.Type.REQUEST_RECEIVED ->
            UsernameSearchResult(profile.username, profile, null, previewContactRequest(them, me))
        UsernameSearchResult.Type.CONTACT_ESTABLISHED ->
            UsernameSearchResult(
                profile.username,
                profile,
                previewContactRequest(me, them),
                previewContactRequest(them, me)
            )
    }
}

private fun previewNotifications(profile: DashPayProfile): List<NotificationItem> {
    val me = "preview-self-id"
    val them = profile.userId
    val dayMillis = 24L * 60 * 60 * 1000
    val now = System.currentTimeMillis()
    // Three sent requests spread across today, yesterday and a few days back so the
    // day-grouping (Today / Yesterday / dated) is exercised by the preview.
    return listOf(
        now - 60_000L,
        now - dayMillis,
        now - 5 * dayMillis
    ).map { ts ->
        NotificationItemContact(
            UsernameSearchResult(profile.username, profile, previewContactRequest(me, them, ts), null)
        )
    }
}

@Composable
private fun DashPayUserPreviewFrame(state: DashPayUserBottomSheetUIState) {
    DashPayUserContent(
        state = state,
        isFullScreen = false,
        onCloseClick = {},
        onSendOrAcceptClick = {},
        onIgnoreClick = {},
        onPayClick = {},
        onNotificationClick = {}
    )
}

@Preview(name = "NONE — no relationship", showBackground = true, widthDp = 428, heightDp = 700)
@Composable
private fun PreviewNone() {
    DashPayUserPreviewFrame(
        state = DashPayUserBottomSheetUIState(
            userData = previewUserData(UsernameSearchResult.Type.NO_RELATIONSHIP)
        )
    )
}

@Preview(name = "INVITING — send pending", showBackground = true, widthDp = 428, heightDp = 700)
@Composable
private fun PreviewInviting() {
    DashPayUserPreviewFrame(
        state = DashPayUserBottomSheetUIState(
            userData = previewUserData(UsernameSearchResult.Type.NO_RELATIONSHIP),
            sendContactRequestState = Resource.loading()
        )
    )
}

@Preview(name = "INVITED — request sent", showBackground = true, widthDp = 428, heightDp = 800)
@Composable
private fun PreviewInvited() {
    val profile = previewProfile()
    DashPayUserPreviewFrame(
        state = DashPayUserBottomSheetUIState(
            userData = previewUserData(UsernameSearchResult.Type.REQUEST_SENT),
            notifications = previewNotifications(profile)
        )
    )
}

@Preview(name = "INVITE_RECEIVED", showBackground = true, widthDp = 428, heightDp = 700)
@Composable
private fun PreviewInviteReceived() {
    DashPayUserPreviewFrame(
        state = DashPayUserBottomSheetUIState(
            userData = previewUserData(UsernameSearchResult.Type.REQUEST_RECEIVED)
        )
    )
}

@Preview(name = "ACCEPTING_INVITE", showBackground = true, widthDp = 428, heightDp = 700)
@Composable
private fun PreviewAcceptingInvite() {
    DashPayUserPreviewFrame(
        state = DashPayUserBottomSheetUIState(
            userData = previewUserData(UsernameSearchResult.Type.REQUEST_RECEIVED),
            sendContactRequestState = Resource.loading()
        )
    )
}

@Preview(name = "FRIENDS — contact established", showBackground = true, widthDp = 428, heightDp = 800)
@Composable
private fun PreviewFriends() {
    val profile = previewProfile()
    DashPayUserPreviewFrame(
        state = DashPayUserBottomSheetUIState(
            userData = previewUserData(UsernameSearchResult.Type.CONTACT_ESTABLISHED),
            notifications = previewNotifications(profile)
        )
    )
}

/**
 * Builds the realistic `toNotificationItems` output for CONTACT_ESTABLISHED:
 * the established row plus an `isInvitationOfEstablished = true` marker whose
 * direction (REQUEST_RECEIVED vs REQUEST_SENT) depends on who sent the request first.
 */
private fun previewEstablishedNotifications(
    profile: DashPayProfile,
    theirRequestFirst: Boolean
): List<NotificationItem> {
    val me = "preview-self-id"
    val them = profile.userId
    val now = System.currentTimeMillis()
    val firstTs = now - 5 * 60_000L
    val secondTs = now - 60_000L

    val (toReq, fromReq) = if (theirRequestFirst) {
        // they → me first (fromContactRequest, earlier), then me → them acceptance (toContactRequest, later)
        previewContactRequest(me, them, secondTs) to previewContactRequest(them, me, firstTs)
    } else {
        // me → them first (toContactRequest, earlier), then them → me acceptance (fromContactRequest, later)
        previewContactRequest(me, them, firstTs) to previewContactRequest(them, me, secondTs)
    }

    val established = UsernameSearchResult(profile.username, profile, toReq, fromReq)
    val invitation = if (theirRequestFirst) {
        established.copy(toContactRequest = null) // → REQUEST_RECEIVED
    } else {
        established.copy(fromContactRequest = null) // → REQUEST_SENT
    }
    return listOf(
        NotificationItemContact(established),
        NotificationItemContact(invitation, isInvitationOfEstablished = true)
    )
}

@Preview(
    name = "FRIENDS — they sent request first, I accepted",
    showBackground = true,
    widthDp = 428,
    heightDp = 800
)
@Composable
private fun PreviewFriendsTheySentFirst() {
    val profile = previewProfile()
    val notifications = previewEstablishedNotifications(profile, theirRequestFirst = true)
    DashPayUserPreviewFrame(
        state = DashPayUserBottomSheetUIState(
            userData = (notifications.first() as NotificationItemContact).usernameSearchResult,
            notifications = notifications
        )
    )
}
@Preview(
    name = "FRIENDS — I sent request first, they accepted - Light",
    showBackground = true,
    widthDp = 428,
    heightDp = 800,
    uiMode = android.content.res.Configuration.UI_MODE_NIGHT_NO
)
@Preview(
    name = "FRIENDS — I sent request first, they accepted - Dark",
    showBackground = true,
    widthDp = 428,
    heightDp = 800,
    uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES
)
@Composable
private fun PreviewFriendsISentFirst() {
    val profile = previewProfile()
    val notifications = previewEstablishedNotifications(profile, theirRequestFirst = false)
    DashWalletTheme {
        DashPayUserPreviewFrame(
            state = DashPayUserBottomSheetUIState(
                userData = (notifications.first() as NotificationItemContact).usernameSearchResult,
                notifications = notifications
            )
        )
    }
}
