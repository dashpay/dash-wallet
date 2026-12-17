/*
 * Copyright 2020 Dash Core Group.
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

package de.schildbach.wallet.ui.dashpay

import android.os.Bundle
import android.os.Handler
import android.text.Editable
import android.view.*
import android.widget.TextView
import androidx.core.text.HtmlCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.transition.MaterialFadeThrough
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.data.UsernameSortOrderBy
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.ui.*
import de.schildbach.wallet.ui.dashpay.user.DashPayUserBottomSheet
import de.schildbach.wallet.ui.main.MainViewModel
import de.schildbach.wallet.ui.payments.PaymentsFragment.Companion.ARG_SOURCE
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceGate
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceOpening
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceSheet
import de.schildbach.wallet.ui.payments.username.UsernamePayAmountFragment
import de.schildbach.wallet.ui.send.SendCoinsActivity
import de.schildbach.wallet.ui.util.InputParser
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.FragmentContactsRootBinding
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.bitcoinj.core.PrefixedChecksummedBytes
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.VerificationException
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.observeOnDestroy
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.KeyboardUtil
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.safeNavigate
import javax.inject.Inject

enum class ContactsScreenMode {
    SEARCH_CONTACTS,
    SELECT_CONTACT,
    VIEW_REQUESTS
}

/** Decision produced by [ContactsIdentityGate] for one blockchainIdentity emission. */
enum class ContactsIdentityRouting {
    /** Identity not loaded yet, or this view is already routed — do nothing. */
    NONE,
    SHOW_CONTACTS,
    SHOW_EVO_UPGRADE
}

/**
 * One-shot identity routing gate for the contacts screen.
 *
 * blockchainIdentity LiveData is populated asynchronously from DataStore and
 * can emit repeatedly (BlockchainIdentityData is not deduped by
 * distinctUntilChanged, and DataStore emits on any preference change), so the
 * first non-null emission decides the routing and later emissions are ignored.
 *
 * The gate is one-shot PER VIEW, so a new instance must be created in
 * onViewCreated. A fragment-scoped flag regressed here: the fragment instance
 * survives a back-stack pop while its view (and binding) are recreated, and
 * the stale resolved flag left the recreated view permanently blank —
 * container hidden, toolbar bare (no title/menu), no adapter or observers.
 */
class ContactsIdentityGate {
    private var resolved = false

    fun route(hasUsername: Boolean?): ContactsIdentityRouting {
        if (hasUsername == null || resolved) {
            return ContactsIdentityRouting.NONE
        }

        resolved = true
        return if (hasUsername) {
            ContactsIdentityRouting.SHOW_CONTACTS
        } else {
            ContactsIdentityRouting.SHOW_EVO_UPGRADE
        }
    }
}

@AndroidEntryPoint
class ContactsFragment : Fragment(),
        ContactSearchResultsAdapter.Listener,
        OnItemClickListener {

    private val binding by viewBinding(FragmentContactsRootBinding::bind)
    private val dashPayViewModel by viewModels<DashPayViewModel>()
    private val mainViewModel by activityViewModels<MainViewModel>()
    private var searchHandler: Handler = Handler()
    private lateinit var searchContactsRunnable: Runnable
    private lateinit var contactsAdapter: ContactSearchResultsAdapter
    private var query = ""
    private var direction = UsernameSortOrderBy.USERNAME
    private val args by navArgs<ContactsFragmentArgs>()
    private var initialSearch = true
    private var searchEventSent = false

    @Inject lateinit var contactPayChoiceGate: ContactPayChoiceGate
    private val payChoiceOpening = ContactPayChoiceOpening()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.fragment_contacts_root, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // DashPayUserBottomSheet is shown on the activity's FragmentManager (via show(activity)),
        // so listen there for its result.
        requireActivity().supportFragmentManager.setFragmentResultListener(
            DashPayUserBottomSheet.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            if (bundle.getBoolean(DashPayUserBottomSheet.KEY_CHANGED, false)) {
                searchContacts()
            }
        }
        // The Core / Shielded choice (MO-1244) is shown on this fragment's child FragmentManager.
        childFragmentManager.setFragmentResultListener(
            ContactPayChoiceSheet.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val contactUserId = bundle.getString(ContactPayChoiceSheet.KEY_CONTACT_USER_ID)
            when (bundle.getString(ContactPayChoiceSheet.KEY_CHOICE)) {
                ContactPayChoiceSheet.CHOICE_CORE -> if (!contactUserId.isNullOrEmpty()) payOnCore(contactUserId)
                ContactPayChoiceSheet.CHOICE_SHIELDED -> ContactPayChoiceSheet.shieldedRecipientOf(bundle)?.let {
                    UsernamePayAmountFragment.open(requireActivity(), it)
                }
            }
        }
        // blockchainIdentity LiveData is populated asynchronously from DataStore.
        // Reading hasIdentity synchronously can return false before the first
        // emission, misrouting users who have a username to the EvoUpgrade screen.
        // The observer can fire repeatedly (BlockchainIdentityData is not deduped
        // by distinctUntilChanged, and DataStore emits on any preference change),
        // so identityResolved makes the routing decision one-shot.
        val identityGate = ContactsIdentityGate()
        binding.container.isVisible = false
        mainViewModel.blockchainIdentity.observe(viewLifecycleOwner) { identityData ->
            when (identityGate.route(identityData?.hasUsername)) {
                ContactsIdentityRouting.SHOW_EVO_UPGRADE -> {
                    // No username: don't initialize the contacts UI or trigger any
                    // platform queries (PlatformRepo/blockchainIdentity are not set
                    // up without a username); just route to the upgrade screen.
                    safeNavigate(ContactsFragmentDirections.contactsToEvoUpgrade())
                }
                ContactsIdentityRouting.SHOW_CONTACTS -> {
                    binding.container.isVisible = true
                    setupContactsViews()
                }
                ContactsIdentityRouting.NONE -> {}
            }
        }
    }

    // Called at most once per view lifecycle (gated by ContactsIdentityGate in
    // onViewCreated); everything here targets the current view's binding, so it
    // must run again whenever the view is recreated.
    private fun setupContactsViews() {
        enterTransition = MaterialFadeThrough()
        binding.appBar.toolbar.setNavigationOnClickListener {
            findNavController().popBackStack()
        }

        if (args.mode == ContactsScreenMode.SEARCH_CONTACTS) {
            binding.appBar.toolbar.inflateMenu(R.menu.contacts_menu)
        }

        binding.appBar.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.contacts_add_contact -> {
                    dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.SEARCH_USER_ICON)
                    searchUser()
                    true
                }
                else -> false
            }
        }

        contactsAdapter = ContactSearchResultsAdapter(this) {
            // TODO: this is weird. Better to have another fragment to display all requests.
            safeNavigate(ContactsFragmentDirections.contactsToContacts(mode = ContactsScreenMode.VIEW_REQUESTS))
        }

        binding.contactList.apply {
            contactsRv.layoutManager = LinearLayoutManager(requireContext())
            contactsRv.adapter = contactsAdapter
            viewLifecycleOwner.observeOnDestroy {
                contactsRv.adapter = null
            }
            contactsAdapter.itemClickListener = this@ContactsFragment

            initViewModel()

            when (args.mode) {
                ContactsScreenMode.VIEW_REQUESTS -> {
                    search.visibility = View.GONE
                    icon.visibility = View.GONE
                    binding.appBar.toolbar.title = getString(R.string.contact_requests_title)
                }
                ContactsScreenMode.SEARCH_CONTACTS -> {
                    // search should be available for all other modes
                    search.doAfterTextChanged { afterSearchTextChanged(it) }
                    search.visibility = View.VISIBLE
                    icon.visibility = View.VISIBLE
                    binding.appBar.toolbar.title = getString(R.string.contacts_title)
                }
                ContactsScreenMode.SELECT_CONTACT -> {
                    search.doAfterTextChanged { afterSearchTextChanged(it) }
                    search.visibility = View.VISIBLE
                    icon.visibility = View.VISIBLE
                    binding.appBar.toolbar.title = getString(R.string.contacts_send_to_contact_title)
                }
            }

            emptyStatePane.searchForUser.setOnClickListener {
                dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.SEARCH_DASH_NETWORK)
                searchUser()
            }

            searchContacts()

            // Developer Mode Feature
            // Hide the invite UI
            emptyStatePane.inviteHintLayout.root.isVisible = de.schildbach.wallet.Constants.SUPPORTS_INVITES
            emptyStatePane.inviteHintLayout.inviteFriendHint.setOnClickListener {
                dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.INVITE_CONTACTS)

                viewLifecycleOwner.lifecycleScope.launch {
                    if (dashPayViewModel.getInviteCount() == 0) {
                        safeNavigate(ContactsFragmentDirections.contactsToInviteFee("contacts"))
                    } else {
                        safeNavigate(ContactsFragmentDirections.contactsToInviteHistory("contacts"))
                    }
                }
            }

            networkErrorLayout.networkErrorSubtitle.setText(R.string.network_error_contact_suggestions)
        }

        binding.root.updatePadding(bottom =
            if (args.ShowNavBar) {
                resources.getDimensionPixelOffset(R.dimen.bottom_nav_bar_height)
            } else {
                0
            }
        )

        viewLifecycleOwner.lifecycleScope.launch {
            mainViewModel.dismissUsernameCreatedCardIfDone()
        }
    }

    private fun showEmptyPane() {
        binding.contactList.suggestionsSearchNoResult.isVisible = true
    }

    private fun initViewModel() {
        dashPayViewModel.searchContactsLiveData.observe(viewLifecycleOwner) {
            imitateUserInteraction()
            if (Status.SUCCESS == it.status) {
                // Re-evaluate the empty-state on every emission, not just the first.
                // Platform sync can deliver an incomplete contact list first (e.g. a
                // mutual contact whose incoming request hasn't synced yet, so it looks
                // like a one-way REQUEST_SENT) and fill in the rest moments later.
                // Gating this on the one-shot initialSearch flag left the empty-state
                // pane stuck on top of contacts that arrived after the first emission.
                if (query.isEmpty() && (args.mode != ContactsScreenMode.VIEW_REQUESTS)) {
                    // Mirror what processResults() actually displays: pending requests
                    // and established (mutual) contacts.
                    val hasContactsToShow = it.data?.any { u ->
                        // Mirrors processResults' three sections, pending
                        // OUTGOING included — otherwise the empty-state pane
                        // covers a list that does have rows.
                        u.isPendingRequest || u.requestSent
                    } ?: false
                    binding.contactList.apply {
                        emptyStatePane.root.isVisible = !hasContactsToShow
                        search.isVisible = hasContactsToShow
                        icon.isVisible = hasContactsToShow
                    }
                }
                initialSearch = false
                if (it.data != null) {
                    processResults(it.data)
                }
            }
        }

        dashPayViewModel.sendContactRequestState.observe(viewLifecycleOwner) {
            imitateUserInteraction()
            contactsAdapter.sendContactRequestWorkStateMap = it
            // A failed accept/send must never be a silent no-op — the row only
            // reverts to its pending state — so surface newly-failed
            // operations started from this screen.
            if (dashPayViewModel.consumeNewSendContactRequestErrors(it).isNotEmpty()) {
                showSendContactRequestError()
            }
        }
        dashPayViewModel.contactsUpdatedLiveData.observe(viewLifecycleOwner) {
            if (it?.data != null && it.data) {
                searchContacts()
            }
        }
        dashPayViewModel.searchUsernamesLiveData.observe(viewLifecycleOwner) {
            if (it.data != null && it.data.isNotEmpty()) {
                showSuggestedUsers(it.data)
            } else {
                showSuggestedUsers(null)
            }
        }
        dashPayViewModel.blockchainStateData.observe(viewLifecycleOwner) {
            it?.apply {
                val networkError = impediments.contains(BlockchainState.Impediment.NETWORK)
                updateNetworkErrorVisibility(networkError)
                contactsAdapter.networkAvailable = !networkError
            }
        }
    }

    private fun updateNetworkErrorVisibility(networkError: Boolean) {
        binding.contactList.networkErrorContainer.isVisible = networkError
    }

    private fun showSuggestedUsers(users: List<UsernameSearchResult>?) {
        val results = contactsAdapter.results

        if (results.isEmpty()) {
            results.add(ContactSearchResultsAdapter.ViewItem(null,
                    ContactSearchResultsAdapter.CONTACT_NO_RESULTS))
        }

        if (users != null) {
            results.add(ContactSearchResultsAdapter.ViewItem(null,
                    ContactSearchResultsAdapter.CONTACTS_SUGGESTIONS_HEADER))
            for (user in users) {
                results.add(ContactSearchResultsAdapter.ViewItem(user,
                        ContactSearchResultsAdapter.CONTACT_SUGGESTION_ROW))
            }
        }

        contactsAdapter.results = results
    }

    private fun showEmptySuggestions() {
        binding.contactList.suggestionsSearchNoResult.isVisible = true
        KeyboardUtil.hideKeyboard(requireContext(), requireView())
        val searchUsersBtn = binding.contactList.suggestionsSearchNoResult.findViewById<View>(R.id.search_for_user_suggestions)
        searchUsersBtn.setOnClickListener {
            dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.SEARCH_DASH_NETWORK)
            searchUser()
        }
        val text = getString(R.string.suggestions_empty_result_part_1) +
                " \"<b>$query</b>\" " + getString(R.string.suggestions_empty_result_part_2)
        val noResultsLabel = binding.contactList.suggestionsSearchNoResult.findViewById<TextView>(R.id.no_results_label)
        noResultsLabel.text = HtmlCompat.fromHtml(text, HtmlCompat.FROM_HTML_MODE_COMPACT)
    }

    override fun onResume() {
        super.onResume()
        dashPayViewModel.updateDashPayState()
    }

    // No onDestroyView reset needed: the identity-routing gate (ContactsIdentityGate) is
    // created per view in onViewCreated, so a recreated view re-runs the full setup.

    private fun processResults(data: List<UsernameSearchResult>) {
        val results = ArrayList<ContactSearchResultsAdapter.ViewItem>()
        val sections = splitContactSections(data)
        // process the requests
        val requests = if (args.mode != ContactsScreenMode.SELECT_CONTACT) {
            sections.incomingPending.toMutableList()
        } else {
            ArrayList()
        }

        val requestCount = requests.size
        if (args.mode != ContactsScreenMode.VIEW_REQUESTS) {
            while (requests.size > 3) {
                requests.remove(requests[requests.size - 1])
            }
        }

        if (requests.isNotEmpty() && args.mode == ContactsScreenMode.SEARCH_CONTACTS) {
            results.add(ContactSearchResultsAdapter.ViewItem(null, ContactSearchResultsAdapter.CONTACT_REQUEST_HEADER, requestCount = requestCount))
            requests.forEach { r -> results.add(ContactSearchResultsAdapter.ViewItem(r, ContactSearchResultsAdapter.CONTACT)) }
        } else if (args.mode == ContactsScreenMode.VIEW_REQUESTS) {
            requests.forEach { r -> results.add(ContactSearchResultsAdapter.ViewItem(r, ContactSearchResultsAdapter.CONTACT)) }
        }
        // process contacts
        val contacts = if (args.mode != ContactsScreenMode.VIEW_REQUESTS)
            sections.established
        else ArrayList()

        if (contacts.isNotEmpty() && args.mode != ContactsScreenMode.VIEW_REQUESTS) {
            results.add(ContactSearchResultsAdapter.ViewItem(null, ContactSearchResultsAdapter.CONTACT_HEADER))
            contacts.forEach { r -> results.add(ContactSearchResultsAdapter.ViewItem(r, ContactSearchResultsAdapter.CONTACT)) }
        }

        // PENDING OUTGOING — requests WE sent that were never reciprocated.
        // These were invisible entirely: PlatformRepo.getFromProfiles drops
        // them unless includeSentPending is set, and nothing set it, so
        // splawik's 32 contacts rendered as 29 (ryszard1951,
        // TheBitcoinBarbie, thedesertlynx63 were the three missing).
        //
        // Their own section, never merged into "My Contacts": a one-way
        // request is not a mutual contact and the list must not imply it is.
        // The three sets are disjoint by construction — incoming-pending is
        // `requestReceived && !requestSent`, established is both, this is
        // `requestSent && !requestReceived` — so no request is ever listed
        // twice. Ownership: the "Contact Requests (N)" section above (and the
        // VIEW_REQUESTS screen behind it) owns INCOMING pending; this section
        // owns OUTGOING pending; the contacts section owns mutual.
        //
        // DIP-15 asymmetry, which is why these rows carry no actions while
        // incoming-pending rows do: a contact request carries the SENDER's
        // xpub. An INCOMING request therefore hands us their key material —
        // we can derive their payment addresses and pay them, and
        // ContactRequestPane.applyReceivedState already shows Pay for that
        // state. An OUTGOING request only gave them OURS, so we have nothing
        // to derive from and paying is impossible; the row (and the detail
        // screen's applySentState) offers no send and no payment history.
        val pendingSent = if (args.mode == ContactsScreenMode.SEARCH_CONTACTS) {
            sections.outgoingPending
        } else {
            emptyList()
        }
        if (pendingSent.isNotEmpty()) {
            results.add(
                ContactSearchResultsAdapter.ViewItem(
                    null,
                    ContactSearchResultsAdapter.CONTACT_REQUEST_SENT_HEADER,
                    requestCount = pendingSent.size
                )
            )
            pendingSent.forEach { r ->
                results.add(ContactSearchResultsAdapter.ViewItem(r, ContactSearchResultsAdapter.CONTACT))
            }
        }
        contactsAdapter.results = results
    }

    override fun onSortOrderChanged(direction: UsernameSortOrderBy) {
        this.direction = direction
        searchContacts()
    }

    override fun onSearchUser() {
        dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.SEARCH_DASH_NETWORK)
        searchUser()
    }

    private fun searchUser() {
        safeNavigate(ContactsFragmentDirections.contactsToSearchUser())
        //startActivity(SearchUserActivity.createIntent(requireContext(), query))
    }

    private fun searchContacts() {
        binding.contactList.suggestionsSearchNoResult.isVisible = false

        if (this::searchContactsRunnable.isInitialized) {
            searchHandler.removeCallbacks(searchContactsRunnable)
        }

        searchContactsRunnable = Runnable {
            contactsAdapter.query = query
            dashPayViewModel.searchContacts(query, direction)
            if (args.mode == ContactsScreenMode.SEARCH_CONTACTS) {
                if (!initialSearch && query.isNotEmpty()) {
                    dashPayViewModel.searchUsernames(query, limit = 3, removeContacts = true)
                }
            }
        }
        searchHandler.postDelayed(searchContactsRunnable, 500)

        if (!searchEventSent && query.isNotEmpty()) {
            searchEventSent = true
            dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.SEARCH_CONTACTS)
        }
    }

    private fun afterSearchTextChanged(s: Editable?) {
        s?.let {
            query = it.toString()
            searchContacts()
        }
    }

    private fun imitateUserInteraction() {
        (requireActivity() as LockScreenActivity).imitateUserInteraction()
    }

    override fun onItemClicked(view: View, usernameSearchResult: UsernameSearchResult) {
        when (args.mode) {
            ContactsScreenMode.SEARCH_CONTACTS, ContactsScreenMode.VIEW_REQUESTS -> {
                DashPayUserBottomSheet.newInstance(usernameSearchResult).show(requireActivity())
            }
            ContactsScreenMode.SELECT_CONTACT -> {
                val contactUserId = usernameSearchResult.toContactRequest?.toUserId ?: return
                // MO-1244: with the shielded runtime on, an established contact gets the Core /
                // Shielded choice first; otherwise (or when the flag cannot be read) Core, as before.
                // Claimed before suspending: a second tap while the gate is read does nothing.
                if (!payChoiceOpening.tryClaim()) return
                viewLifecycleOwner.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        if (contactPayChoiceGate.isEnabled()) {
                            ContactPayChoiceSheet.show(childFragmentManager, usernameSearchResult.dashPayProfile)
                        } else {
                            payOnCore(contactUserId)
                        }
                    } finally {
                        payChoiceOpening.release()
                    }
                }
            }
        }
    }

    /** The contact payment on Core: SendCoins with the contact's identity id, as Send to username always did. */
    private fun payOnCore(contactUserId: String) {
        handleString(contactUserId, true, R.string.scan_to_pay_username_dialog_message)
    }

    override fun onAcceptRequest(usernameSearchResult: UsernameSearchResult, position: Int) {
        dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.ACCEPT_REQUEST)
        dashPayViewModel.sendContactRequest(usernameSearchResult.fromContactRequest!!.userId)
    }

    override fun onIgnoreRequest(usernameSearchResult: UsernameSearchResult, position: Int) {
    }

    private fun showSendContactRequestError() {
        // The only contact-request action on this screen is accepting an
        // incoming request (onAcceptRequest → sendContactRequest), so use the
        // accept wording.
        AdaptiveDialog.create(
            R.drawable.ic_warning_yellow_circle,
            getString(R.string.accept_contact_request_error_title),
            getString(R.string.accept_contact_request_error_message),
            getString(R.string.button_ok)
        ).show(requireActivity())
    }

    private fun handleString(input: String, fireAction: Boolean, errorDialogTitleResId: Int) {
        object : InputParser.StringInputParser(input, true) {

            override fun handlePaymentIntent(paymentIntent: PaymentIntent) {
                if (fireAction) {
                    paymentIntent.source = arguments?.getString(ARG_SOURCE) ?: ""
                    SendCoinsActivity.start(requireContext(), null, paymentIntent, true)
                } else {

                }
            }

            override fun error(ex: Exception?, messageResId: Int, vararg messageArgs: Any) {
                if (fireAction) {
                    val dialog = AdaptiveDialog.create(
                        R.drawable.ic_error,
                        getString(errorDialogTitleResId),
                        if (messageArgs.isNotEmpty()) {
                            getString(messageResId, messageArgs)
                        } else {
                            getString(messageResId)
                        },
                        getString(R.string.button_close),
                        null
                    )
                    dialog.isMessageSelectable = true
                    dialog.show(requireActivity())
                } else {
                    // pass
                }
            }

            override fun handlePrivateKey(key: PrefixedChecksummedBytes) {
                // ignore
            }

            @Throws(VerificationException::class)
            override fun handleDirectTransaction(tx: Transaction) {
                // ignore
            }
        }.parse()
    }
}

/**
 * The three DISJOINT sections the contacts screen renders, from one contact
 * feed. Pure — host-testable.
 *
 * Disjoint by construction ([UsernameSearchResult.type]): a request is either
 * incoming-only, outgoing-only or mutual, so nothing is ever listed twice and
 * a one-way request is never merged into "My Contacts".
 *
 * @property incomingPending they asked us and we have not accepted — the
 *   "Contact Requests (N)" section. Actionable: their request carried THEIR
 *   xpub, so we can derive their addresses and pay them (DIP-15).
 * @property established mutual.
 * @property outgoingPending we asked them and they have not reciprocated —
 *   informational only: our request carried only OUR xpub, so we have no key
 *   material to derive their addresses from and cannot pay them.
 */
internal data class ContactSections(
    val incomingPending: List<UsernameSearchResult>,
    val established: List<UsernameSearchResult>,
    val outgoingPending: List<UsernameSearchResult>
)

internal fun splitContactSections(data: List<UsernameSearchResult>) = ContactSections(
    incomingPending = data.filter { it.requestReceived && !it.requestSent },
    established = data.filter { it.requestSent && it.requestReceived },
    outgoingPending = data.filter { it.requestSent && !it.requestReceived }
)
