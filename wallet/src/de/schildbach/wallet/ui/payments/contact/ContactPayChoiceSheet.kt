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

package de.schildbach.wallet.ui.payments.contact

import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.ui.payments.username.ShieldedPayRecipient
import de.schildbach.wallet.ui.payments.username.usernameForDisplay
import de.schildbach.wallet_test.R
import org.dash.wallet.common.databinding.DialogComposeSheetBinding
import org.dash.wallet.common.ui.components.ActionItem
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.Menu
import org.dash.wallet.common.ui.components.MyImages
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.components.TopNavBase
import org.dash.wallet.common.ui.dialogs.OffsetDialogFragment
import org.dash.wallet.common.ui.viewBinding

/**
 * The Core / Shielded choice for a contact (MO-1244), opened by picking a contact in Send to
 * username and by Pay on a contact's profile, before any amount is entered. Figma 7391:53127
 * ('Bottom sheet "Send > Sent to"'), with iOS's status line under Shielded
 * (`ContactPayChoiceSheet.swift`).
 *
 * The host shows it on its child FragmentManager ([show]) and gets the choice back as a fragment
 * result ([REQUEST_KEY]): Core continues to the host's own Core payment; Shielded to the amount
 * screen (MO-1246), with the recipient the check read ([shieldedRecipientOf]).
 */
@AndroidEntryPoint
class ContactPayChoiceSheet : OffsetDialogFragment(org.dash.wallet.common.R.layout.dialog_compose_sheet) {

    companion object {
        const val TAG = "contact_pay_choice"
        const val REQUEST_KEY = "ContactPayChoiceSheet_result"
        const val KEY_CHOICE = "choice"
        const val KEY_CONTACT_USER_ID = "contact_user_id"

        /** The chosen recipient's username, for External Send to name a contact whose profile is not cached. */
        const val KEY_CONTACT_USERNAME = "contact_username"
        const val CHOICE_CORE = "core"
        const val CHOICE_SHIELDED = "shielded"

        /** Shielded only: the recipient as the check read it ([shieldedRecipientOf]). */
        private const val KEY_USERNAME = "username"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_CONTACT_ID = "contact_id"

        private const val ARG_PROFILE = "profile"

        fun newInstance(profile: DashPayProfile) = ContactPayChoiceSheet().apply {
            arguments = bundleOf(ARG_PROFILE to profile)
        }

        /**
         * Show the choice for [profile] on [fragmentManager], once: a tap while it is up does
         * nothing. Shown synchronously ([showNow]), so the sheet is found by its tag as soon as
         * this returns and the host's [ContactPayChoiceOpening] can be released.
         */
        fun show(fragmentManager: FragmentManager, profile: DashPayProfile) {
            if (fragmentManager.findFragmentByTag(TAG) != null || fragmentManager.isStateSaved) return
            newInstance(profile).showNow(fragmentManager, TAG)
        }

        /**
         * The recipient of a Shielded choice's [result]: whom the check found payable, with the
         * display name of their freshly read profile. Null for any other result, or one without
         * a username or identity id.
         */
        fun shieldedRecipientOf(result: Bundle): ShieldedPayRecipient? {
            if (result.getString(KEY_CHOICE) != CHOICE_SHIELDED) return null
            val identityId = result.getString(KEY_CONTACT_USER_ID)?.takeIf { it.isNotBlank() } ?: return null
            val username = result.getString(KEY_USERNAME)?.takeIf { it.isNotBlank() } ?: return null
            return ShieldedPayRecipient(
                username = username,
                identityId = identityId,
                displayName = result.getString(KEY_DISPLAY_NAME),
                contactId = result.getString(KEY_CONTACT_ID)
            )
        }
    }

    override val backgroundStyle: Int = R.style.PrimaryBackground
    override val expandToContent: Boolean = true

    private val binding by viewBinding(DialogComposeSheetBinding::bind)
    private val viewModel by viewModels<ContactPayChoiceViewModel>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val profile = arguments?.let { BundleCompat.getParcelable(it, ARG_PROFILE, DashPayProfile::class.java) }
        if (profile == null) {
            dismissAllowingStateLoss()
            return
        }
        viewModel.open(profile)
        binding.composeContainer.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        binding.composeContainer.setContent {
            DashWalletTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                ContactPayChoiceContent(
                    state = state,
                    onClose = ::dismiss,
                    onCore = { choose(CHOICE_CORE, state.contactUserId, state.username) },
                    onShielded = { chooseShielded(state) },
                    onCheckAgain = viewModel::recheck
                )
            }
        }
    }

    /** Shielded is chosen only while the check found the recipient payable (its row is live then). */
    private fun chooseShielded(state: ContactPayChoiceUIState) {
        val available = state.shielded as? ShieldedAvailability.Available ?: return
        setFragmentResult(
            REQUEST_KEY,
            bundleOf(
                KEY_CHOICE to CHOICE_SHIELDED,
                KEY_CONTACT_USER_ID to available.contactUserId,
                KEY_USERNAME to state.username,
                KEY_DISPLAY_NAME to available.displayName,
                KEY_CONTACT_ID to available.contactId
            )
        )
        dismiss()
    }

    private fun choose(choice: String, contactUserId: String, username: String) {
        setFragmentResult(
            REQUEST_KEY,
            bundleOf(KEY_CHOICE to choice, KEY_CONTACT_USER_ID to contactUserId, KEY_CONTACT_USERNAME to username)
        )
        dismiss()
    }
}

/**
 * The Shielded row's status line: what a private payment does, or why it cannot be chosen now.
 * The recipient is called a contact only when they are one, by the rule that offers Core
 * ([coreAvailabilityOf]); while that is unknown, "username" is true for anyone. Only
 * [R.string.contact_pay_choice_username_shielded_available] takes an argument: the username.
 */
@StringRes
internal fun shieldedStatusRes(shielded: ShieldedAvailability, core: CoreAvailability): Int {
    val isContact = core == CoreAvailability.Available
    return when (shielded) {
        ShieldedAvailability.Checking -> R.string.contact_pay_choice_checking
        is ShieldedAvailability.Available ->
            if (isContact) {
                R.string.contact_pay_choice_shielded_available
            } else {
                R.string.contact_pay_choice_username_shielded_available
            }
        ShieldedAvailability.CouldNotCheck -> R.string.contact_pay_choice_could_not_check
        is ShieldedAvailability.Unavailable -> when (shielded.reason) {
            ShieldedUnavailableReason.NOT_PUBLISHED ->
                if (isContact) {
                    R.string.contact_pay_choice_not_published
                } else {
                    R.string.contact_pay_choice_username_not_published
                }
            ShieldedUnavailableReason.USERNAME_MOVED -> R.string.contact_pay_choice_username_moved
            ShieldedUnavailableReason.EARLIER_PAYMENT_PENDING ->
                if (isContact) {
                    R.string.contact_pay_choice_payment_pending
                } else {
                    R.string.contact_pay_choice_username_payment_pending
                }
            ShieldedUnavailableReason.USERNAME_UNKNOWN ->
                if (isContact) {
                    R.string.contact_pay_choice_username_unknown
                } else {
                    R.string.contact_pay_choice_username_not_known
                }
            ShieldedUnavailableReason.USERNAME_NOT_FOUND -> R.string.contact_pay_choice_username_not_found
        }
    }
}

/**
 * What the Shielded row shows: still checking until the (local, quick) Core read has said whether
 * the recipient is a contact, so its text never changes from the username to the contact wording.
 */
internal fun shownShielded(state: ContactPayChoiceUIState): ShieldedAvailability =
    if (state.core == CoreAvailability.Checking) ShieldedAvailability.Checking else state.shielded

/**
 * Figma 7391:53127: a 74 dp toolbar (centered "Send to", close at the end), then the 380 dp menu
 * 10 dp below with the Core and Shielded balance Action items.
 */
@Composable
internal fun ContactPayChoiceContent(
    state: ContactPayChoiceUIState,
    onClose: () -> Unit,
    onCore: () -> Unit,
    onShielded: () -> Unit,
    onCheckAgain: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(74.dp),
            contentAlignment = Alignment.Center
        ) {
            TopNavBase(
                leadingPart = false,
                trailingIcon = MyImages.NavBarClose,
                trailingContentDescription = stringResource(R.string.contact_pay_choice_close),
                onTrailingClick = onClose,
                title = stringResource(R.string.contact_pay_choice_title)
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Menu {
            val coreAvailable = state.core == CoreAvailability.Available
            val coreCouldNotCheck = state.core == CoreAvailability.CouldNotCheck
            // Never offered to a non-contact (MO-1245): the row is not shown at all.
            if (state.core != CoreAvailability.NotOffered) {
                ActionItem(
                    title = stringResource(R.string.contact_pay_choice_core),
                    icon = org.dash.wallet.common.R.drawable.ic_dash_blue_filled,
                    // Could not be checked keeps the row live for its Check again button only.
                    enabled = coreAvailable || coreCouldNotCheck,
                    subtitle = if (coreCouldNotCheck) {
                        stringResource(R.string.contact_pay_choice_could_not_check)
                    } else {
                        null
                    },
                    trailingButtonText = if (coreCouldNotCheck) stringResource(R.string.contact_pay_choice_check_again) else null,
                    trailingButtonStyle = Style.TintedBlue,
                    onTrailingButtonClick = if (coreCouldNotCheck) onCheckAgain else null,
                    onClick = if (coreAvailable) onCore else null
                )
            }
            val shielded = shownShielded(state)
            val couldNotCheck = shielded == ShieldedAvailability.CouldNotCheck
            ActionItem(
                title = stringResource(R.string.contact_pay_choice_shielded),
                icon = R.drawable.ic_shielded_balance,
                // Could not be checked keeps the row live for its Check again button only.
                enabled = shielded is ShieldedAvailability.Available || couldNotCheck,
                subtitle = stringResource(
                    shieldedStatusRes(shielded, state.core),
                    usernameForDisplay(state.username)
                ),
                subtitleMaxLines = 2,
                trailingButtonText = if (couldNotCheck) stringResource(R.string.contact_pay_choice_check_again) else null,
                trailingButtonStyle = Style.TintedBlue,
                onTrailingButtonClick = if (couldNotCheck) onCheckAgain else null,
                onClick = if (shielded is ShieldedAvailability.Available) onShielded else null
            )
        }
        // content.wrapper's 60 dp bottom padding holds Figma's 34 dp home indicator, which the
        // sheet's system-bar inset replaces here.
        Spacer(modifier = Modifier.height(26.dp))
    }
}

@Preview(name = "Pay choice light", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Pay choice dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ContactPayChoicePreview() {
    DashWalletTheme {
        ContactPayChoiceContent(
            state = ContactPayChoiceUIState(
                username = "bob",
                core = CoreAvailability.Available,
                shielded = ShieldedAvailability.CouldNotCheck
            ),
            onClose = {},
            onCore = {},
            onShielded = {},
            onCheckAgain = {}
        )
    }
}
