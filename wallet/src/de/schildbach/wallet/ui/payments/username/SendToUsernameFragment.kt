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

import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.ui.compose_views.ProfileAvatar
import de.schildbach.wallet.ui.dashpay.user.DashPayUserBottomSheet
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceGate
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceOpening
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceSheet
import de.schildbach.wallet.ui.payments.send.ExternalSendFragment
import de.schildbach.wallet_test.R
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.dash.wallet.common.ui.components.AddressField
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyImages
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.Size
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.components.TopNavBase
import javax.inject.Inject

/**
 * Send → Send to username (MO-1245), in Basic and Advanced mode: the Contacts screen of Figma
 * 7352:51013 — a "Username" search field over the contacts that match — with the other usernames
 * on Platform that match under them. A row opens the Core / Shielded pay choice
 * ([ContactPayChoiceSheet]) directly, as the contact picker did: Core is offered for a contact
 * (whose request the wallet holds) and hidden for anyone else, who can be paid privately only.
 * No contact request is created on the way. See [usernameRowTap] for when the choice is off.
 */
@AndroidEntryPoint
class SendToUsernameFragment : Fragment() {

    private val viewModel by viewModels<SendToUsernameViewModel>()

    @Inject lateinit var contactPayChoiceGate: ContactPayChoiceGate
    private val payChoiceOpening = ContactPayChoiceOpening()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                DashWalletTheme {
                    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                    SendToUsernameScreen(
                        uiState = uiState,
                        onBack = { findNavController().popBackStack() },
                        onQueryChanged = viewModel::onQueryChanged,
                        onRetry = viewModel::retry,
                        onRowClick = ::onRowClick
                    )
                }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // The Core / Shielded choice (MO-1244) is shown on this fragment's child FragmentManager,
        // which restores it after a configuration change; the listener is registered again here.
        childFragmentManager.setFragmentResultListener(
            ContactPayChoiceSheet.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val contactUserId = bundle.getString(ContactPayChoiceSheet.KEY_CONTACT_USER_ID)
            when (bundle.getString(ContactPayChoiceSheet.KEY_CHOICE)) {
                ContactPayChoiceSheet.CHOICE_CORE -> if (!contactUserId.isNullOrEmpty()) {
                    payOnCore(contactUserId, bundle.getString(ContactPayChoiceSheet.KEY_CONTACT_USERNAME))
                }
                ContactPayChoiceSheet.CHOICE_SHIELDED -> ContactPayChoiceSheet.shieldedRecipientOf(bundle)?.let {
                    UsernamePayAmountFragment.open(requireActivity(), it)
                }
            }
        }
    }

    private fun onRowClick(row: UsernameRow) {
        // Claimed before suspending: a second tap while the gate is read does nothing.
        if (!payChoiceOpening.tryClaim()) return
        viewLifecycleOwner.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                when (usernameRowTap(contactPayChoiceGate.isEnabled(), row)) {
                    UsernameRowTap.PAY_CHOICE ->
                        ContactPayChoiceSheet.show(childFragmentManager, row.result.dashPayProfile)
                    UsernameRowTap.CORE -> payOnCore(row.userId, row.result.dashPayProfile.username)
                    UsernameRowTap.PROFILE -> activity?.let { DashPayUserBottomSheet.newInstance(row.result).show(it) }
                }
            } finally {
                payChoiceOpening.release()
            }
        }
    }

    /**
     * The contact payment on Core: External Send with the contact, as the profile sheet and the
     * contact picker ([de.schildbach.wallet.ui.dashpay.ContactsFragment]) pay a contact. Both
     * screens are in `nav_home`, so back returns here.
     */
    private fun payOnCore(contactUserId: String, username: String?) {
        ExternalSendFragment.payContact(findNavController(), contactUserId, username)
    }
}

/** What a tap on a Send to username row does ([usernameRowTap]). */
internal enum class UsernameRowTap {
    /** The Core / Shielded pay choice, which itself offers Core only for a contact. */
    PAY_CHOICE,

    /** Pay the contact on Core straight away, as the contact picker does without the choice. */
    CORE,

    /** The profile sheet: a non-contact while the choice is off has nothing to pay on here. */
    PROFILE
}

/**
 * A row opens the pay choice whenever it is on ([ContactPayChoiceGate.isEnabled]), contact or
 * not. Off (the shielded flag turned off, or unreadable, after this screen opened), a contact —
 * anyone whose request the wallet holds, the Core rule — is paid on Core as before, and anyone
 * else gets their profile.
 */
internal fun usernameRowTap(payChoiceEnabled: Boolean, row: UsernameRow): UsernameRowTap = when {
    payChoiceEnabled -> UsernameRowTap.PAY_CHOICE
    row.result.requestReceived -> UsernameRowTap.CORE
    else -> UsernameRowTap.PROFILE
}

@Composable
internal fun SendToUsernameScreen(
    uiState: SendToUsernameUIState,
    onBack: () -> Unit,
    onQueryChanged: (String) -> Unit,
    onRetry: () -> Unit,
    onRowClick: (UsernameRow) -> Unit
) {
    val colors = LocalDashColors.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.backgroundPrimary)
    ) {
        TopNavBase(
            leadingIcon = MyImages.MenuChevron,
            leadingContentDescription = stringResource(R.string.send_to_username_back),
            onLeadingClick = onBack,
            trailingPart = false,
            centralPart = false
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Text(
                text = stringResource(R.string.send_to_username_title),
                // Figma "Large title (bold)": 34/41, weight 650.
                style = MyTheme.Typography.HeadlineLargeBold.copy(fontSize = 34.sp, lineHeight = 41.sp),
                color = colors.textPrimary
            )
            // Figma "menu": 6 dp card padding + 14 dp content inset, 20 dp between its parts.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.backgroundSecondary, RoundedCornerShape(20.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                AddressField(
                    value = uiState.query,
                    onValueChange = onQueryChanged,
                    label = stringResource(R.string.send_to_username_field_label),
                    placeholder = stringResource(R.string.send_to_username_placeholder),
                    showScanIcon = false
                )
                if (uiState.contacts.isNotEmpty()) {
                    Section(stringResource(R.string.send_to_username_section_contacts), uiState.contacts, onRowClick)
                }
                NetworkSection(uiState, onRetry, onRowClick)
            }
        }
    }
}

@Composable
private fun NetworkSection(uiState: SendToUsernameUIState, onRetry: () -> Unit, onRowClick: (UsernameRow) -> Unit) {
    val colors = LocalDashColors.current
    when (val network = uiState.network) {
        NetworkResults.Idle -> {}
        NetworkResults.Loading -> Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), color = colors.dashBlue, strokeWidth = 2.dp)
        }
        NetworkResults.Error -> Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.send_to_username_error),
                style = MyTheme.Typography.Footnote,
                color = colors.textSecondary
            )
            DashButton(
                text = stringResource(R.string.send_to_username_retry),
                style = Style.TintedBlue,
                size = Size.Small,
                stretch = false,
                onClick = onRetry
            )
        }
        is NetworkResults.Loaded -> if (network.rows.isNotEmpty()) {
            Section(stringResource(R.string.send_to_username_section_others), network.rows, onRowClick)
        } else if (uiState.contacts.isEmpty()) {
            Text(
                text = stringResource(R.string.send_to_username_no_results),
                style = MyTheme.Typography.Footnote,
                color = colors.textSecondary,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** Figma "Contacts": a 13 sp label over 40 dp-avatar rows (username, then display name). */
@Composable
private fun Section(title: String, rows: List<UsernameRow>, onRowClick: (UsernameRow) -> Unit) {
    val colors = LocalDashColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = title, style = MyTheme.Typography.FootnoteMedium, color = colors.textSecondary)
        rows.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onRowClick(row) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ProfileAvatar(
                    avatarUrl = row.avatarUrl,
                    username = row.username,
                    modifier = Modifier.size(40.dp),
                    avatarHash = row.avatarHash
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = row.username,
                        style = MyTheme.Typography.BodyLargeMedium,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (row.displayName.isNotEmpty()) {
                        Text(
                            text = row.displayName,
                            style = MyTheme.Typography.Footnote,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Preview(name = "Send to username light", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Send to username dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SendToUsernamePreview() {
    fun row(id: String, name: String, display: String) =
        UsernameRow(UsernameSearchResult(name, DashPayProfile(id, name, display), null, null))
    DashWalletTheme {
        SendToUsernameScreen(
            uiState = SendToUsernameUIState(
                query = "b",
                contacts = listOf(row("1", "bob", "Bob Lee")),
                network = NetworkResults.Loaded(listOf(row("2", "bobby", "")))
            ),
            onBack = {},
            onQueryChanged = {},
            onRetry = {},
            onRowClick = {}
        )
    }
}
