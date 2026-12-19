package de.schildbach.wallet.ui.username.request

import android.os.Bundle
import android.os.Handler
import android.text.TextWatcher
import android.text.Editable
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.navArgs
import com.google.android.material.textfield.TextInputLayout
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import org.dash.wallet.common.services.AuthenticationManager
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.ui.main.needsNewName
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation
import de.schildbach.wallet.ui.dashpay.DashPayViewModel
import de.schildbach.wallet.ui.username.CreateUsernameActions
import de.schildbach.wallet.ui.username.UsernameType
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.FragmentRequestUsernameBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.dash.wallet.common.InteractionAwareActivity
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.KeyboardUtil
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.safeNavigate
import org.dashj.platform.dashpay.UsernameRequestStatus
import org.dashj.platform.sdk.platform.Names
import java.util.Date

@AndroidEntryPoint
open class RequestUsernameFragment : Fragment(R.layout.fragment_request_username) {

    @Inject
    lateinit var authManager: AuthenticationManager
    private val binding by viewBinding(FragmentRequestUsernameBinding::bind)

    private val dashPayViewModel: DashPayViewModel by activityViewModels()
    private val requestUserNameViewModel by activityViewModels<RequestUserNameViewModel>()
    private val args by navArgs<RequestUsernameFragmentArgs>()
    
    // Username type determines which field to use in the ViewModel
    private var usernameType: UsernameType = UsernameType.Primary

    private var handler: Handler = Handler()
    private lateinit var checkUsernameNotExistRunnable: Runnable
    private lateinit var keyboardUtil: KeyboardUtil

    // Guards the post-completion route/finish: the identity observer can emit
    // repeatedly and the dialog dismiss can race it, but the completion must
    // route and finish exactly once (a contested completion would otherwise
    // stack a second More-screen activity).
    private var completionHandled = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requestUserNameViewModel.setCreateUsernameArgs(dashPayViewModel.createUsernameArgs)
        // Fresh fee quote on every flow entry: the activity-scoped ViewModel's
        // init read may have failed (legacy fallback) or predate a 13→14 activation.
        requestUserNameViewModel.refreshContestedFees()
        
        // Get username type from arguments if provided. Consider error states
        usernameType = if (dashPayViewModel.createUsernameArgs?.actions == CreateUsernameActions.REUSE_TRANSACTION) {
            reuseEntryUsernameType(requestUserNameViewModel.identity, args.usernameType)
        } else {
            args.usernameType
        }

        binding.title.text = when (usernameType) {
            UsernameType.Primary -> getString(R.string.request_your_username)
            UsernameType.Secondary -> getString(R.string.request_instant_username)
        }

        binding.titleBar.setNavigationOnClickListener {
            requireActivity().finish()
        }

        binding.usernameInput.doOnTextChanged { text, _, _, _ ->
            val username = text.toString()
            binding.inputWrapper.isEndIconVisible = username.isNotEmpty()

            processUsername(username)
            (requireActivity() as? InteractionAwareActivity)?.imitateUserInteraction()
        }

        binding.usernameInput.setOnEditorActionListener { _, _, _ ->
            if (binding.requestUsernameButton.isEnabled) {
                onContinue()
            }

            true
        }

        if (usernameType == UsernameType.Secondary) {
            val primaryUsername = requestUserNameViewModel.requestedUserName!!
            binding.usernameInput.setText(primaryUsername)
            
            // Set selection to the end so user can only type after the dash
            binding.usernameInput.setSelection(primaryUsername.length)
            
            // Add TextWatcher to prevent editing the prefix part and restrict suffix to digits 2-9
            binding.usernameInput.addTextChangedListener(object : TextWatcher {
                private var isUpdating = false
                
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdating || s == null) return
                    
                    val currentText = s.toString()
                    
                    // Ensure text starts with primary username
                    if (!currentText.startsWith(primaryUsername)) {
                        isUpdating = true
                        s.clear()
                        s.append(primaryUsername)
                        binding.usernameInput.setSelection(primaryUsername.length)
                        isUpdating = false
                        return
                    }
                    
//                    // Check suffix for invalid characters (only allow digits 2-9)
//                    val suffix = currentText.substring(primaryUsername.length)
//                    val validSuffix = suffix.filter { it in '0'..'9' }
//
//                    if (suffix != validSuffix) {
//                        isUpdating = true
//                        s.clear()
//                        s.append(primaryUsername + validSuffix)
//                        binding.usernameInput.setSelection(primaryUsername.length + validSuffix.length)
//                        isUpdating = false
//                    }
                }
            })
        }

        requestUserNameViewModel.inviteBalance.observe(viewLifecycleOwner) {
            processUsername(binding.usernameInput.text.toString())
        }

        binding.inputWrapper.endIconMode = TextInputLayout.END_ICON_CUSTOM
        binding.inputWrapper.setEndIconOnClickListener {
            if (usernameType == UsernameType.Secondary) {
                // For secondary usernames, only clear the suffix part
                val primaryUsername = requestUserNameViewModel.requestedUserName ?: return@setEndIconOnClickListener
                binding.usernameInput.setText(primaryUsername)
                binding.usernameInput.setSelection(primaryUsername.length)
            } else {
                binding.usernameInput.text?.clear()
            }
        }

        binding.requestUsernameButton.isEnabled = false
        binding.requestUsernameButton.setOnClickListener {
            onContinue()
        }

        binding.usernameVotingInfoBtn.setOnClickListener {
            safeNavigate(RequestUsernameFragmentDirections.requestsToUsernameVotingInfoFragment(true))
        }

        lifecycleScope.launchWhenCreated {
            delay(250) // Wait for the dialog animation to finish before raising keyboard
            showKeyboard()
        }

        // The submit-status handler (navigate-home-on-submit / error /
        // ambiguous) is the SHARED component every username-flow screen
        // installs — see UsernameSubmitStatusDialogs (Brian: submitting
        // silently dropped back to the entry screen with no feedback).
        UsernameSubmitStatusDialogs(this, requestUserNameViewModel, authManager) {
            // The request has been handed off: the creation keeps running
            // (foreground service / app scope) and the home identity tile
            // reports the result, so finish there now instead of showing a
            // modal. Route contested completions to the More screen's
            // voting tile, non-contested ones back to Home.
            finishAfterCompletion()
        }.observe()

        // One ADVISORY platform-health probe per screen entry: warn when
        // the platform side lags the local chain (asset-lock operations
        // will retry for extra minutes) — never gates the button.
        requestUserNameViewModel.checkNetworkHealth()

        requestUserNameViewModel.uiState.observe(viewLifecycleOwner) {
            binding.networkSlowContainer.isVisible = it.networkSlow

            // Hide voting period elements for Secondary username type (instant usernames)
            binding.votingPeriodProgress.isVisible = it.checkingUsername && usernameType != UsernameType.Secondary
            binding.votingPeriodContainer.isVisible = !it.checkingUsername && usernameType != UsernameType.Secondary

            // The row LABELS follow the same split as below (see the
            // inviteBalance observer): the GENERAL validity rules serve the
            // plain (non-invite) flow AND a contested-tier invite — both can
            // request contested names, so the non-contested qualifiers would
            // sit unmatched under a perfectly valid contested name (observed
            // live: "briantestagain" over two empty qualifier circles —
            // Brian). Only an invite RESTRICTED to non-contested names (or
            // unreadable tier) shows the qualifier rows — and the checkmarks
            // must be computed from the SAME rule set as the labels.
            val generalValidityRows = !requestUserNameViewModel.isUsingInvite() ||
                requestUserNameViewModel.isInviteForContestedNames()
            if (generalValidityRows) {
                binding.checkLetters.setImageResource(
                    getCheckMarkImage(it.usernameCharactersValid, it.usernameTooShort)
                )
                binding.checkLength.setImageResource(
                    getCheckMarkImage(it.usernameLengthValid, it.usernameTooShort)
                )
            } else {
                // The qualifiers are meet-ONE-of, so each row is LITERAL:
                // green only when ITS rule matched, neutral when unmatched
                // (the other rule may still qualify — an unmatched rule is
                // not an error), red only for a real validity problem on
                // that dimension (illegal character / over the 23-char max).
                binding.checkLetters.setImageResource(
                    getCheckMarkImage(
                        check = it.usernameCharactersValid && it.usernameNonContestedChars,
                        empty = it.usernameTooShort ||
                            (it.usernameCharactersValid && !it.usernameNonContestedChars)
                    )
                )
                binding.checkLength.setImageResource(
                    getCheckMarkImage(
                        check = it.usernameLengthValid && it.usernameNonContestedLength,
                        empty = it.usernameTooShort ||
                            (it.usernameLengthValid && !it.usernameNonContestedLength)
                    )
                )
            }
            val isInviteContested = requestUserNameViewModel.isUsingInvite() && requestUserNameViewModel.isInviteForContestedNames()
            // The button's enabled state + label follow the pure gate
            // (see usernameSubmitButtonState): the shielded funding path
            // reflects the LIVE pool status, so while it is still syncing
            // the button is a disabled "Preparing shielded balance…" pending
            // state that re-enables automatically at READY. Computed once
            // here so the red insufficient-funds surface can be suppressed in
            // lock-step with it (Fix D).
            val buttonState = usernameSubmitButtonState(
                usernameType = usernameType,
                // The EFFECTIVE source, not the raw field: a contested name
                // the pool cannot fund falls back to the Dash-balance path
                // (Mo-973), and that submission must not gate on shielded
                // pool readiness it does not use.
                paymentSource = requestUserNameViewModel.effectivePaymentSourceFor(it.usernameContestable),
                shieldedSyncStatus = it.shieldedSyncStatus,
                enoughBalance = it.enoughBalance,
                usernameExists = it.usernameExists,
                usernameContestable = it.usernameContestable,
                usernameBlocked = it.usernameBlocked,
                fundingNoteAnchored = it.fundingNoteAnchored
            )
            // While the shielded pool is still preparing, its balance is a
            // mid-sync placeholder — the affordability gate reads `false` and
            // would flash the red "insufficient/unavailable funds" row for a
            // moment before the pool settles (Fix D). Treat balance as unknown
            // (neutral, not red) until the pool is READY; legitimate red
            // errors resume the instant the button leaves PreparingShielded.
            val shieldedPreparing = buttonState == UsernameSubmitButtonState.PreparingShielded
            // secondaryNameSameAsPrimary is part of the ENTRY condition, not just the
            // disabled branch below. checkUsernameValid stops NEW lookups for a colliding
            // name, and usernameCheckResultIsCurrent now drops a result whose label the
            // field has moved on from — so the stale write this originally defended
            // against can no longer land. It stays because it guards a different thing:
            // usernameSubmitButtonState takes no collision input at all, and for a
            // Secondary enables on `!usernameExists && !usernameContestable`, which a
            // contested primary satisfies on its own (it is absent from the unique index
            // until its vote resolves). Without this term a legitimate, current verdict
            // for the bare primary would enable submit for the duplicate.
            if (it.usernameCharactersValid && it.usernameLengthValid && it.usernameCheckSuccess &&
                !it.secondaryNameSameAsPrimary
            ) {
                binding.checkAvailable.setImageResource(getCheckMarkImage(!it.usernameExists))
                binding.checkBalance.setImageResource(
                    getCheckMarkImage(it.enoughBalance, empty = shieldedPreparing)
                )
                // binding.walletBalanceContainer.isVisible = !it.enoughBalance
                if ((!requestUserNameViewModel.isUsingInvite() || isInviteContested) && usernameType != UsernameType.Secondary) {
                    binding.walletBalanceContainer.isVisible = !it.enoughBalance && !shieldedPreparing
                    if (it.requiredAmount.isNotEmpty()) {
                        // The settling variant explains the non-obvious case:
                        // the DISPLAY balance covers the fee but the funds the
                        // asset-lock build can actually select (final BIP44
                        // coins) do not — the plain "you need X DASH" copy
                        // would contradict the balance the user can see.
                        binding.balanceRequirementText.text = if (it.fundsSettling) {
                            getString(
                                R.string.request_username_balance_settling,
                                it.requiredAmount
                            )
                        } else {
                            getString(
                                R.string.request_username_balance_requirement_amount,
                                it.requiredAmount
                            )
                        }
                    }

                    if (it.usernameContestable || it.usernameContested) {
                        val startDate = Date(it.votingPeriodStart)
                        val endDate = Date(startDate.time + UsernameRequest.VOTING_PERIOD_MILLIS)
                        if (it.votingPeriodStart == -1L && System.currentTimeMillis() - it.votingPeriodStart > UsernameRequest.VOTING_PERIOD_MILLIS) {
                            binding.votingPeriodContainer.isVisible = false
                        } else if (it.votingPeriodStart == -1L && System.currentTimeMillis() - it.votingPeriodStart > UsernameRequest.SUBMIT_PERIOD_MILLIS) {
                            binding.votingPeriodContainer.isVisible = false
                        } else {
                            val dateFormat = DateFormat.getMediumDateFormat(context)
                            binding.votingPeriod.text = getString(
                                R.string.request_voting_range,
                                dateFormat.format(endDate)
                            )
                            binding.votingPeriodContainer.isVisible = true
                        }
                    } else {
                        binding.votingPeriodContainer.isVisible = false
                    }
                } else {
                    binding.votingPeriodContainer.isVisible = false
                    // For Secondary username type, always hide wallet balance
                    if (usernameType == UsernameType.Secondary) {
                        binding.walletBalanceContainer.isVisible = false
                    }
                }

                binding.usernameAvailableContainer.isVisible = true
                when {
                    it.usernameBlocked && it.usernameContestable -> {
                        binding.usernameAvailableMessage.text = getString(R.string.request_username_unavailable)
                        binding.checkAvailable.setImageResource(getCheckMarkImage(false))
                        binding.votingPeriodContainer.isVisible = false
                    }

                    it.usernameExists -> {
                        binding.usernameAvailableMessage.text = getString(R.string.request_username_taken)
                        binding.checkAvailable.setImageResource(getCheckMarkImage(false, false))
                        binding.votingPeriodContainer.isVisible = false
                    }

                    it.usernameContestable && (it.votingPeriodStart == -1L && System.currentTimeMillis() - it.votingPeriodStart > UsernameRequest.VOTING_PERIOD_MILLIS) -> {
                        // the submission period has ended, let us just say the username is taken
                        binding.usernameAvailableMessage.text = getString(R.string.request_username_taken)
                        binding.checkAvailable.setImageResource(getCheckMarkImage(false, false))
                        binding.votingPeriodContainer.isVisible = false
                    }

                    it.usernameContestable -> {
                        // voting period container will be visible
                        binding.usernameAvailableContainer.isVisible = false
                    }

                    else -> {
                        binding.usernameAvailableMessage.text = getString(R.string.request_username_available)
                        binding.checkAvailable.setImageResource(getCheckMarkImage(true))
                    }
                }
                // Apply the button gate computed above (Fix B): the shielded
                // funding path reflects the LIVE pool status, so while it is
                // still syncing the button is a disabled "Preparing shielded
                // balance…" pending state that re-enables automatically at
                // READY — never a stale-cache enabled button that lets a
                // submit reach the SDK and bounce. L1 path is unaffected.
                // ...and never while a submission is being routed: it was taken at the tap
                binding.requestUsernameButton.isEnabled =
                    buttonState == UsernameSubmitButtonState.Enabled && !it.usernameSubmitPreflight
                binding.requestUsernameButton.setText(
                    if (buttonState == UsernameSubmitButtonState.PreparingShielded) {
                        R.string.username_preparing_shielded_balance
                    } else {
                        R.string.request_username
                    }
                )
                // The shield is still confirming/syncing (button reads
                // "Preparing shielded balance…") — surface the privacy-window
                // advisory just above the button until the pool reaches READY.
                binding.shieldedWaitContainer.isVisible =
                    buttonState == UsernameSubmitButtonState.PreparingShielded

                // The confirm dialog is raised by USER ACTION only — the Continue
                // button (onContinue), skipping the verify prompt, and
                // VerifyIdentityFragment's own call right after verify(). There
                // used to be a fourth trigger here, firing off observed state
                // whenever `usernameVerified` was seen true, and it was the odd one
                // out: the flag is sticky on an ACTIVITY-scoped view model and
                // `Flow.observe` replays the StateFlow on every STARTED transition
                // (repeatOnLifecycle), so a later screen in the flow received a
                // stale true and raised the dialog by itself — on the
                // instant-username step, unbidden. It was also redundant: the verify
                // path it existed to resume already opens the dialog from
                // VerifyIdentityFragment before navigating back.
                //
                // The input is locked only while a submit is actually in flight.
                // This used to latch isFocusable = false with nothing anywhere
                // setting it back, so once it fired the screen was inert — the field
                // could not be typed in and back was the only way out. Derive it from
                // the state each emission so it is restored the moment the submit
                // ends.
                // Also while a submission is being routed (its preflight): an edit then would not
                // be what is submitted.
                val inputLocked = it.usernameRequestSubmitting || it.usernameSubmitPreflight
                binding.usernameInput.isFocusable = !inputLocked
                binding.usernameInput.isFocusableInTouchMode = !inputLocked
                if (inputLocked) {
                    hideKeyboard()
                }
            } else {
                binding.votingPeriodContainer.isVisible = false
                binding.walletBalanceContainer.isVisible = false
                // Fail-closed surface: the button is disabled either way
                // (usernameCheckSuccess is false), but a lookup failure has
                // to SAY so — silence here read as "available" before the
                // check was made fail-closed.
                // Same fail-closed surface for the instant name that is really
                // the contested one again (MO-973 report 3): the button is already
                // disabled, but silence would read as "still typing" when the
                // screen pre-filled the primary and the user pressed on.
                binding.usernameAvailableContainer.isVisible =
                    it.usernameCheckFailed || it.secondaryNameSameAsPrimary
                if (it.secondaryNameSameAsPrimary) {
                    binding.usernameAvailableMessage.text =
                        getString(R.string.request_username_same_as_contested)
                    binding.checkAvailable.setImageResource(getCheckMarkImage(false, false))
                } else if (it.usernameCheckFailed) {
                    binding.usernameAvailableMessage.text = getString(R.string.username_check_failed)
                    binding.checkAvailable.setImageResource(getCheckMarkImage(false, false))
                }
                binding.requestUsernameButton.isEnabled = false
                // No completed check yet — the "Preparing…" label only
                // applies where the button would otherwise be enabled, so
                // keep the normal label here.
                binding.requestUsernameButton.setText(R.string.request_username)
                binding.shieldedWaitContainer.isVisible = false
            }
        }

        keyboardUtil = KeyboardUtil(requireActivity().window, binding.root)
        val binding = this.binding
        keyboardUtil.setOnKeyboardShownChanged { isShown ->
            val params = binding.topStack.layoutParams as ViewGroup.MarginLayoutParams
            params.topMargin = resources.getDimensionPixelSize(if (isShown) {
                R.dimen.create_username_shift
            } else {
                R.dimen.zero_dp
            })
            binding.topStack.layoutParams = params
        }

        requestUserNameViewModel.inviteBalance.observe(viewLifecycleOwner) {
            // ONE tier value drives the notice, the requirement rows and (via
            // computeBalanceGate) the submit button, so the screen can no longer
            // contradict itself the way it did on the S22: a notice reading
            // "only a non-contested username" above a contested name with the
            // Request Username button enabled.
            val inviteTier = requestUserNameViewModel.inviteTier()
            val isInviteForContestedNames = inviteTier == InviteUsernameTier.CONTESTED
            val isInviteContested = requestUserNameViewModel.isUsingInvite() && isInviteForContestedNames
            // Qualifier rows ONLY for an invite restricted to non-contested
            // names; the plain flow and a contested-tier invite both show the
            // general validity rules (same split as the checkmark binding).
            val restrictedToNonContested = requestUserNameViewModel.isUsingInvite() &&
                !isInviteForContestedNames
            binding.charLengthRequirement.text = getString(
                if (restrictedToNonContested) {
                    R.string.request_username_length_requirement_noncontested
                } else {
                    R.string.request_username_length_requirement
                }
            )
            
            // Hide length requirement for Secondary usernames
            binding.charLengthRequirement.isVisible = usernameType != UsernameType.Secondary
            binding.checkLength.isVisible = usernameType != UsernameType.Secondary
            binding.allowedCharsRule.text = getString(
                if (restrictedToNonContested) {
                    R.string.request_username_character_requirement_invite_noncontested
                } else {
                    R.string.request_username_character_requirement
                }
            )
            binding.inviteOnlyNoncontested.isVisible = requestUserNameViewModel.isUsingInvite() &&
                    !isInviteForContestedNames
            // Only claim "non-contested only" when the invite's funding is
            // actually readable and says so. When it is not (a shielded invite
            // whose link carries no note value) the copy must not assert a
            // restriction the app cannot verify.
            binding.inviteOnlyNoncontestedMessage.setText(
                if (inviteTier == InviteUsernameTier.UNKNOWN) {
                    R.string.request_username_invitation_unknown_tier_message
                } else {
                    R.string.request_username_invitation_only_noncontested_message
                }
            )
            // Header copy follows the rows: "meet ONE of these criteria"
            // only above the qualifier rows (their semantics are meet-one-of);
            // the general validity rows are meet-ALL, so the plain flow says
            // "must meet these criteria". An unreadable invite keeps its
            // softer descriptive variant.
            binding.usernameRequirements.isVisible =
                !isInviteContested && usernameType != UsernameType.Secondary
            binding.usernameRequirements.setText(
                when {
                    restrictedToNonContested && inviteTier == InviteUsernameTier.UNKNOWN ->
                        R.string.request_username_requirements_message_invite_unknown_tier
                    restrictedToNonContested ->
                        R.string.request_username_requirements_message_invite_noncontested
                    else -> R.string.request_username_requirements_message
                }
            )
        }

        dashPayViewModel.blockchainIdentity.observe(viewLifecycleOwner) {
            if (it?.usernameRequested == UsernameRequestStatus.LOST_VOTE || it?.usernameRequested == UsernameRequestStatus.LOCKED) {
                return@observe
            }
            if (it?.creationStateErrorMessage != null) {
                // why are we closing, we should allow the user to chose a new name
                // requireActivity().finish()
            } else if ((it?.creationState?.ordinal ?: 0) > IdentityCreationState.NONE.ordinal) {
                // A submit this session finishes to Home the moment it is
                // handed off (the submitting rising edge, via
                // UsernameSubmitStatusDialogs' navigate-home callback), so
                // this identity-state path only serves entries that find a
                // creation ALREADY in flight (no submit this session): flip
                // straight to the completion route. The submitting guard
                // keeps the two from racing / double-routing. Contested
                // completions route to the More screen's voting tile instead
                // of Home (see finishAfterCompletion).
                // Nor while this session's submit is being routed: a name-only retry's start write
                // moves the record before it is accepted, and finishing then could cancel it.
                if (!requestUserNameViewModel.uiState.value.submissionUnderway) {
                    finishAfterCompletion()
                }
            }
        }
        binding.nonContestedNameInfoButton.setOnClickListener {
            UsernameTypesDialog().show(requireActivity())
        }
    }

    /**
     * Sets the username in the appropriate ViewModel field based on the username type
     */
    private fun setUsernameInViewModel(username: String) {
        when (usernameType) {
            UsernameType.Primary -> requestUserNameViewModel.requestedUserName = username
            UsernameType.Secondary -> requestUserNameViewModel.requestedUsernameSecondary = username
        }
    }

    private fun processUsername(username: String) {
        binding.requestUsernameButton.isEnabled = false
        if (username.isNotEmpty()) {
            val usernameIsValid = requestUserNameViewModel.checkUsernameValid(username, usernameType)

            if (usernameIsValid) { // ensure username meets basic rules before making a Platform query
                checkUsername(username)
            } else {
                if (this::checkUsernameNotExistRunnable.isInitialized) {
                    handler.removeCallbacks(checkUsernameNotExistRunnable)
                    dashPayViewModel.searchUsername(null)
                }
            }
        } else {
            requestUserNameViewModel.reset()
        }
    }

    private fun getCheckMarkImage(check: Boolean, empty: Boolean = false): Int {
        return when {
            empty -> R.drawable.ic_check_circle_empty
            check -> R.drawable.ic_check_circle_green
            else -> R.drawable.ic_error_circle
        }
    }

    /**
     * End the create-username flow, routing to where the completed username
     * belongs: a CONTESTED / in-voting username has no home welcome tile —
     * its status lives on the More screen's username-voting tile — so bring
     * MainActivity forward on the More tab (the established
     * `createIntent(destination)` path, mirroring ShieldedTransferExecutor's
     * post-success route) before finishing. Non-contested completions return
     * to Home, where fix (a)'s welcome tile shows. Shared by both finish
     * sites (the L1 processing-dialog dismiss and the identity-state
     * observer) and guarded so it runs exactly once.
     *
     * An already-registered INSTANT name outranks the contested one: when
     * the identity has a usable username the wallet is ready, so the
     * completion lands on Home even with a contested request still in
     * voting (see [usernameCompletionRoute]/[hasUsableUsername]).
     */
    private fun finishAfterCompletion() {
        if (completionHandled) return
        completionHandled = true
        finishUsernameCreationToCompletionRoute(dashPayViewModel, requestUserNameViewModel)
    }

    private suspend fun skipVerificationSaved(): Boolean {
        if (usernameType != UsernameType.Primary || requestUserNameViewModel.skipVerification()) return true
        AdaptiveDialog.create(
            R.drawable.ic_error,
            getString(R.string.something_wrong_title),
            getString(R.string.username_skip_verification_not_saved),
            getString(R.string.close),
            null
        ).show(requireActivity()) { }
        return false
    }

    private suspend fun checkViewConfirmDialog() {
        // TODO: Can we cancel the request?
        if (requestUserNameViewModel.hasUserCancelledVerification()) {
            authenticateThenSubmit(this, authManager, requestUserNameViewModel)
        } else {
            when (usernameType) {
                UsernameType.Primary -> safeNavigate(
                    RequestUsernameFragmentDirections.requestsToConfirmUsernameRequestDialog(
                        requestUserNameViewModel.requestedUserName!!,
                        usernameType
                    )
                )
                UsernameType.Secondary -> safeNavigate(
                    RequestUsernameSecondaryFragmentDirections.requestsInstantToConfirmUsernameRequestDialog(
                        requestUserNameViewModel.requestedUsernameSecondary
                            ?: binding.usernameInput.text.toString(),
                        usernameType
                    )
                )
            }
        }
    }

    private fun showKeyboard() {
        binding.usernameInput.requestFocus()
        KeyboardUtil.showSoftKeyboard(requireContext(), binding.usernameInput)
    }

    private fun hideKeyboard() {
        KeyboardUtil.hideKeyboard(requireContext(), binding.usernameInput)
    }

    private fun checkUsername(username: String) {
        if (this::checkUsernameNotExistRunnable.isInitialized) {
            handler.removeCallbacks(checkUsernameNotExistRunnable)
        }
        checkUsernameNotExistRunnable = Runnable {
            requestUserNameViewModel.checkUsername(username)
        }
        handler.postDelayed(checkUsernameNotExistRunnable, 600)
    }

    private fun onContinue() {
        val username = binding.usernameInput.text.toString()
        if (!requestUserNameViewModel.hasAvailableResultFor(username)) {
            // the button state can lag the input; never continue without a current result for this name
            processUsername(username)
            return
        }
        KeyboardUtil.hideKeyboard(requireContext(), binding.usernameInput)

        if (requestUserNameViewModel.uiState.value.usernameContestable) {
            AdaptiveDialog.create(
                R.drawable.ic_verify_identity,
                getString(R.string.verify_your_identity),
                getString(
                    R.string.if_somebody
                ),
                getString(
                    R.string.skip
                ),
                getString(
                    R.string.verify
                )
            ).show(requireActivity()) {
                if (it == null) return@show
                setUsernameInViewModel(binding.usernameInput.text.toString())
                if (it == true) {
                    // Use primary directions for both types - verify fragment will handle both
                    safeNavigate(
                        RequestUsernameFragmentDirections.requestUsernameFragmentToVerifyIdentityFragment(
                            binding.usernameInput.text.toString(),
                            usernameType
                        )
                    )
                } else {
                    lifecycleScope.launch {
                        if (skipVerificationSaved()) checkViewConfirmDialog()
                    }
                }
            }
        } else {
            lifecycleScope.launch {
                if (!skipVerificationSaved()) return@launch
                setUsernameInViewModel(binding.usernameInput.text.toString())
                checkViewConfirmDialog()
            }
        }
    }
}

/**
 * The ONE post-completion route-and-finish for the create-username flow,
 * shared by EVERY exit of the username processing dialog so they cannot
 * disagree: [RequestUsernameFragment]'s explicit dismiss / back / cancel,
 * its auto-dismiss (the identity state machine reaching a terminal state,
 * ~30s in), and [VerifyIdentityFragment]'s two equivalents — which used to
 * `finish()` blindly back to whatever screen happened to be underneath.
 *
 * The destination itself is [usernameCompletionRoute]'s pure decision.
 */
internal fun Fragment.finishUsernameCreationToCompletionRoute(
    dashPayViewModel: DashPayViewModel,
    requestUserNameViewModel: RequestUserNameViewModel
) {
    val identityData = dashPayViewModel.blockchainIdentity.value
    // The PRIMARY name of this creation: the persisted identity's username
    // when available, else the shared ViewModel's requested name (every
    // fragment of a dual flow shares the activity-scoped ViewModel, so this
    // holds the contested primary even when the SECONDARY screen is the one
    // finishing).
    val primaryName = identityData?.username
        ?: requestUserNameViewModel.requestedUserName
    val primaryContestable = try {
        primaryName?.let { Names.isUsernameContestable(it) } == true
    } catch (e: Exception) {
        false
    }
    val route = usernameCompletionRoute(
        creationState = identityData?.creationState,
        usernameContestable = requestUserNameViewModel.uiState.value.usernameContestable,
        primaryUsernameContestable = primaryContestable,
        // PERSISTED secondary name only — the requested-name field would
        // claim a usable username before the secondary pass registered it.
        usableUsernameActive = hasUsableUsername(
            creationState = identityData?.creationState,
            usernameSecondary = identityData?.usernameSecondary
        )
    )
    if (route == UsernameCompletionRoute.MORE) {
        startActivity(MainActivity.createIntent(requireContext(), R.id.moreFragment))
    } else {
        startActivity(MainActivity.createIntent(requireContext(), R.id.walletFragment))
    }
    requireActivity().finish()
}

/**
 * Which name a REUSE_TRANSACTION entry asks for, given the record it reuses. A failed name-only
 * retry ([SdkTransparentUsernameCreation.NAME_ONLY_RETRY_ERROR]) always replaces the primary, even
 * when the identity keeps a registered secondary, and so does a taken name on the primary's step
 * (a dual request's primary rejected as a duplicate). Both are checked before the older heuristic,
 * which reads "a secondary at USERNAME_REGISTERING with an error" as a failed secondary.
 */
internal fun reuseUsernameType(identityData: BlockchainIdentityData?, fallback: UsernameType): UsernameType {
    if (identityData == null || !identityData.creationError) return fallback
    return when {
        SdkTransparentUsernameCreation.isNameOnlyRetryError(identityData.creationStateErrorMessage) -> UsernameType.Primary
        // A taken name on the primary's own step: the primary is what was rejected (the SDK
        // registers it first, the secondary has its own registering state), so it is replaced.
        identityData.creationState == IdentityCreationState.USERNAME_REGISTERING &&
            needsNewName(identityData.creationStateErrorMessage) -> UsernameType.Primary
        identityData.usernameSecondary != null &&
            identityData.creationState == IdentityCreationState.USERNAME_REGISTERING -> UsernameType.Secondary
        identityData.creationState == IdentityCreationState.USERNAME_REGISTERING -> UsernameType.Primary
        else -> fallback
    }
}

/**
 * The name a REUSE_TRANSACTION screen asks for: the instant-name screen ([requested] Secondary,
 * reached from the confirmation of a replacement primary) always asks for the secondary; only the
 * primary entry follows the reused record ([reuseUsernameType]). Letting the record's old error
 * flip the instant screen to Primary made the typed instant name overwrite the replacement.
 */
internal fun reuseEntryUsernameType(identityData: BlockchainIdentityData?, requested: UsernameType): UsernameType =
    if (requested == UsernameType.Secondary) UsernameType.Secondary else reuseUsernameType(identityData, requested)
