/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.ui.payments

import android.app.Activity
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.ui.dashpay.ContactsScreenMode
import de.schildbach.wallet.ui.dashpay.DashPayViewModel
import de.schildbach.wallet.ui.dashpay.FrequentContactsAdapter
import de.schildbach.wallet.ui.dashpay.OnContactItemClickListener
import de.schildbach.wallet.ui.more.connections.ConnectAvailability
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.payments.PaymentsFragment.Companion.ARG_SOURCE
import org.dash.wallet.common.payments.parsers.AddressNetwork
import de.schildbach.wallet.Constants
import de.schildbach.wallet.ui.more.connections.sign.openSignRequest
import org.dash.wallet.common.payments.parsers.PaymentIntentParserException
import de.schildbach.wallet.ui.send.SendCoinsActivity
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.FragmentPaymentsPayBinding
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.payments.parsers.DashPaymentIntentParser
import org.dash.wallet.common.payments.parsers.PaymentIntentParser
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.scan.ScanActivity
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.safeNavigate
import javax.inject.Inject

@AndroidEntryPoint
class PaymentsPayFragment : Fragment(R.layout.fragment_payments_pay), OnContactItemClickListener {
    companion object {
        @JvmStatic
        fun newInstance(source: String): PaymentsPayFragment {
            val fragment = PaymentsPayFragment()
            val args = Bundle()
            args.putString(ARG_SOURCE, source)
            fragment.arguments = args
            return fragment
        }
    }

    private var frequentContactsAdapter: FrequentContactsAdapter = FrequentContactsAdapter()
    private val dashPayViewModel by viewModels<DashPayViewModel>()
    @Inject lateinit var analytics: AnalyticsService
    @Inject lateinit var blockchainIdentityDataDao: BlockchainIdentityConfig
    private val binding by viewBinding(FragmentPaymentsPayBinding::bind)

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val intent = result.data

        if (result.resultCode == Activity.RESULT_OK && intent != null) {
            val input = intent.getStringExtra(ScanActivity.INTENT_EXTRA_RESULT)
            input?.let { handleString(input) }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.contactsBtn.isVisible = false

        dashPayViewModel.hasContacts.observe(viewLifecycleOwner) {
            binding.contactsBtn.isVisible = it
        }

        binding.contactsBtn.setOnClickListener {
            handleSelectContact()
        }

        binding.scanBtn.setOnClickListener {
            analytics.logEvent(AnalyticsConstants.SendReceive.SCAN_TO_SEND, mapOf())
            val intent = ScanActivity.getTransitionIntent(activity, binding.scanBtn)
            scanLauncher.launch(intent)
        }

        binding.sendBtn.setOnClickListener {
            analytics.logEvent(AnalyticsConstants.SendReceive.SEND_TO_ADDRESS, mapOf())
            val navController = findNavController()

            // Only from a host that declares the action (either payments screen), so a
            // second tap after navigating away does nothing.
            if (navController.currentDestination?.getAction(R.id.payments_to_addressInput) != null) {
                navController.navigate(PaymentsFragmentDirections.paymentsToAddressInput())
            }
        }

        binding.frequentContactsRv.layoutManager = LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false)
        binding.frequentContactsRv.adapter = this.frequentContactsAdapter
        this.frequentContactsAdapter.itemClickListener = this

        initViewModel()
    }

    private fun initViewModel() {
        dashPayViewModel.blockchainIdentity.observe(viewLifecycleOwner) {
            val visibility = if (it == null) View.GONE else View.VISIBLE
            binding.contactsPane.visibility = visibility
        }
        binding.frequentContactsRv.visibility = View.GONE
        dashPayViewModel.frequentContacts.observe(viewLifecycleOwner) { frequentContacts ->
            if (frequentContacts.isEmpty()) {
                binding.frequentContactsRv.visibility = View.GONE
                // TODO: how do we show an arrow
                // binding.payByContactSelect.showForwardArrow(false)
            } else {
                binding.frequentContactsRv.visibility = View.VISIBLE
                // TODO: how do we show an arrow
                // binding.payByContactSelect.showForwardArrow(true)
            }
            binding.frequentContactsRv.visibility = binding.frequentContactsRv.visibility

            if (frequentContacts.isNotEmpty()) {
                val results = arrayListOf<UsernameSearchResult>()
                results.addAll(frequentContacts)
                frequentContactsAdapter.results = results
            }
        }
    }

    private fun handleSelectContact() {
        dashPayViewModel.logEvent(AnalyticsConstants.UsersContacts.TAB_SEND_TO_CONTACT)
        findNavController().navigate(
            PaymentsFragmentDirections.paymentsToContacts(
                ShowNavBar = false,
                mode = ContactsScreenMode.SELECT_CONTACT,
                source = arguments?.getString(ARG_SOURCE) ?: ""
            )
        )
    }

    private fun handleString(input: String) {
        if (ConnectAvailability.isEnabled && DashConnectUri.isConnectUri(input)) {
            // DashConnect QR, handled by the Connections screen. Where the feature is off
            // these URIs fall through to the normal unrecognised-QR error rather than opening a
            // screen that only reports the feature is unavailable.
            if (!findNavController().openSignRequest(input)) {
                safeNavigate(PaymentsFragmentDirections.paymentsToConnections(input))
            }
            return
        }
        lifecycleScope.launch {
            try {
                val paymentIntent = DashPaymentIntentParser(AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id)).parse(input, true)
                paymentIntent.source = arguments?.getString(ARG_SOURCE) ?: ""
                SendCoinsActivity.start(requireContext(), paymentIntent)
            } catch (ex: PaymentIntentParserException) {
                AdaptiveDialog.create(
                    R.drawable.ic_error,
                    getString(R.string.error),
                    ex.localizedMessage.format(resources),
                    getString(R.string.button_dismiss)
                ).show(requireActivity())
            }
        }
    }

    private fun handleContactId(id: String) {
        val paymentIntent = PaymentIntent.fromUserId(id)
        paymentIntent.source = arguments?.getString(ARG_SOURCE) ?: ""
        SendCoinsActivity.start(requireContext(), paymentIntent)
    }

    override fun onItemClicked(view: View, usernameSearchResult: UsernameSearchResult) {
        handleContactId(usernameSearchResult.fromContactRequest!!.userId)
    }
}
