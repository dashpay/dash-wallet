/*
 * Copyright (c) 2024. Dash Core Group.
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
package de.schildbach.wallet.ui.more

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.Constants
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.DialogContactSupportBinding
import kotlinx.coroutines.launch
import org.dash.wallet.common.SecureActivity
import org.dash.wallet.common.ui.LockScreenAware
import org.dash.wallet.common.ui.LockScreenHost
import org.dash.wallet.common.ui.dialogs.OffsetDialogFragment
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.observe
import org.slf4j.LoggerFactory

/**
 * @author Samuel Barbosa
 */
@AndroidEntryPoint
class ContactSupportDialogFragment : OffsetDialogFragment(R.layout.dialog_contact_support), LockScreenAware {
    private val binding by viewBinding(DialogContactSupportBinding::bind)
    private val viewModel: ContactSupportViewModel by viewModels()

    /** The report's hold on the auto-logout timer, once one is started. */
    private var autoLogoutHold: AutoLogoutHold? = null

    override val forceExpand = false

    companion object {
        const val TITLE = "title"
        const val MESSAGE = "message"
        const val STACK_TRACE = "stack"
        const val CONTEXTUAL_DATA = "data"
        const val IS_CRASH = "is_crash"
        private val log = LoggerFactory.getLogger(ContactSupportDialogFragment::class.java)

        @JvmStatic
        fun newInstance(
            title: String,
            message: String,
            contextualData: String? = null,
            stackTrace: String? = null,
            isCrash: Boolean = false
        ): ContactSupportDialogFragment {
            val fragment = ContactSupportDialogFragment()
            fragment.arguments = bundleOf(
                TITLE to title,
                MESSAGE to message,
                STACK_TRACE to stackTrace,
                CONTEXTUAL_DATA to contextualData,
                IS_CRASH to isCrash
            )
            return fragment
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        isCancelable = false
        arguments?.getString(TITLE)?.let {
            binding.title.text = it
        }
        arguments?.getString(MESSAGE)?.let {
            binding.reportIssueDialogMessage.text = it
        }
        binding.reportIssueDialogMessage.doAfterTextChanged {
            imitateUserInteraction()
        }

        binding.submitReport.setOnClickListener {
            sendReport()
        }
        binding.dismissButton.setOnClickListener {
            dismiss()
        }
        arguments?.getString(CONTEXTUAL_DATA)?.let {
            viewModel.contextualData = it
        }
        arguments?.getString(STACK_TRACE)?.let {
            viewModel.stackTrace = it
        }
        arguments?.getBoolean(IS_CRASH)?.let {
            viewModel.isCrash = it
        }
        viewModel.status.observe(viewLifecycleOwner) {
            val newStatus = when (it) {
                ReportGenerationStatus.Logs -> getString(R.string.report_issue_dialog_status_application_log)
                ReportGenerationStatus.Packages -> getString(R.string.report_issue_dialog_status_installed_packages)
                ReportGenerationStatus.ParityBreakdown -> getString(R.string.report_issue_dialog_status_parity_breakdown)
                ReportGenerationStatus.ApplicationInfo -> getString(R.string.report_issue_dialog_status_application_info)
                ReportGenerationStatus.WalletDump -> getString(R.string.report_issue_dialog_status_wallet_dump)
                ReportGenerationStatus.StackTrace -> getString(R.string.report_issue_dialog_status_stack_trace)
                ReportGenerationStatus.DeviceInfo -> getString(R.string.report_issue_dialog_status_device_info)
                ReportGenerationStatus.BackgroundTraces -> getString(R.string.report_issue_dialog_status_background_traces)
                ReportGenerationStatus.ContextualInfo -> getString(R.string.report_issue_dialog_status_contextual_info)
                ReportGenerationStatus.Finishing -> getString(R.string.report_issue_dialog_status_finishing)
                else -> ""
            }
            binding.status.isVisible = newStatus.isNotEmpty()
            binding.status.text = newStatus
        }
    }

    // The lock screen stops the timer and dismisses this sheet, and restarts the timer itself
    // once the user unlocks.
    override fun onLockScreenActivated() {
        autoLogoutHold?.abandon()
    }

    // Every way the sheet goes away, not only dismiss(): a configuration change recreates it
    // without one, and the recreated sheet can start a report while this one's still collects.
    override fun onDestroyView() {
        autoLogoutHold?.release()
        super.onDestroyView()
    }

    private fun imitateUserInteraction() {
        requireActivity().onUserInteraction()
    }

    private fun sendReport() {
        // One report at a time: a second tap would race the first over the same
        // files in the report directory (a failed collection deletes its partial
        // output). Send comes back only if the report is built but not delivered.
        binding.submitReport.isEnabled = false
        val owner = viewLifecycleOwner
        // Captured now: the activity may be gone by the time the report is
        // built, and the timer it restores lives in the application.
        val secureActivity = requireActivity() as? SecureActivity
        val hold = AutoLogoutHold(
            stopTimer = { secureActivity?.turnOffAutoLogout() },
            startTimer = { secureActivity?.turnOnAutoLogout() }
        )
        autoLogoutHold = hold
        owner.lifecycleScope.launch {
            binding.reportGenerationProgressContainer.isVisible = true
            val description = binding.reportIssueDialogDescription.text.toString()
            val collectDeviceInfo = binding.reportIssueDialogCollectDeviceInfo.isChecked
            val collectInstalledPackages = binding.reportIssueDialogCollectInstalledPackages.isChecked
            val collectApplicationLog = binding.reportIssueDialogCollectApplicationLog.isChecked
            val collectWalletDump = binding.reportIssueDialogCollectWalletDump.isChecked
            val delivered = deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                autoLogoutHold = hold,
                isLocked = { (activity as? LockScreenHost)?.lockScreenDisplayed == true },
                build = {
                    // The sections keep their own failures (reportSection); this is the
                    // backstop for anything outside them. An exception escaping this
                    // coroutine crashed the app, which relaunched to the home screen
                    // with no chooser and nothing sent — so a failure here still sends
                    // the user's description, and says why the rest is missing.
                    viewModel.createReportOrFallback(
                        description,
                        collectDeviceInfo,
                        collectInstalledPackages,
                        collectApplicationLog,
                        collectWalletDump
                    )
                },
                deliver = { (reportText, attachments) ->
                    if (startSend(viewModel.subject(), reportText, attachments)) {
                        viewModel.onReportHandedOff()
                    }
                    binding.reportGenerationProgressContainer.isVisible = false
                    dismiss()
                }
            )
            if (!delivered) {
                // Locked at handoff: this sheet can be above the PIN screen (a crash sheet
                // shown at launch is added after the lock screen's dismissal sweep), so let
                // the user send it again once unlocked.
                binding.reportGenerationProgressContainer.isVisible = false
                binding.submitReport.isEnabled = true
            }
        }
    }

    // must call this function when the dialog is dismissed
    override fun dismiss() {
        // A report still being built keeps running after the sheet closes; releasing its hold
        // now means its own release later is a no-op, so it cannot restart the timer while the
        // next sheet's report holds it.
        val hold = autoLogoutHold
        if (hold != null) {
            hold.release()
        } else {
            (requireActivity() as? SecureActivity)?.turnOnAutoLogout()
        }
        super.dismiss()
    }

    /** Opens the chooser; false if it could not be opened. */
    private fun startSend(subject: CharSequence?, text: CharSequence, attachments: ArrayList<Uri>): Boolean {
        val intent: Intent
        if (attachments.isEmpty()) {
            intent = Intent(Intent.ACTION_SEND)
            intent.setType("message/rfc822")
        } else if (attachments.size == 1) {
            intent = Intent(Intent.ACTION_SEND)
            intent.setType("text/plain")
            intent.putExtra(Intent.EXTRA_STREAM, attachments[0])
        } else {
            intent = Intent(Intent.ACTION_SEND_MULTIPLE)
            intent.setType("text/plain")
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, attachments)
        }
        intent.putExtra(Intent.EXTRA_EMAIL, arrayOf(Constants.REPORT_EMAIL))
        if (subject != null) intent.putExtra(Intent.EXTRA_SUBJECT, subject)
        intent.putExtra(Intent.EXTRA_TEXT, text)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try {
            requireContext().startActivity(
                Intent.createChooser(
                    intent,
                    requireContext().getString(R.string.report_issue_dialog_mail_intent_chooser)
                )
            )
            log.info("invoked chooser for sending issue report")
            true
        } catch (x: Exception) {
            Toast.makeText(context, R.string.report_issue_dialog_mail_intent_failed, Toast.LENGTH_LONG).show()
            // The class only: the report text is in this intent, and its
            // message can carry it (wallet.log is attached to the next report).
            log.error("report issue failed: {}", x.javaClass.simpleName)
            false
        }
    }
}

/**
 * Builds a support report, then hands it over once [lifecycle] is RESUMED.
 *
 * The report can take half a minute (the parity breakdown alone waits up to 30 s), and the
 * user often switches apps meanwhile. Once the sheet's host is stopped its state is saved, so
 * dismissing it then throws `IllegalStateException` ("Can not perform this action after
 * onSaveInstanceState") and crashes the app, and a backgrounded app may not be allowed to open
 * the chooser at all. So [deliver] (open the chooser, close the sheet) runs only when the user
 * is back, which is at once if they never left.
 *
 * Auto-logout is off only while the report is built: [autoLogoutHold] is released as soon as
 * [build] returns or fails, before the wait. Its timer advances only while it runs, so leaving it
 * off for the wait would let a user who comes back after the timeout in without the PIN. If the
 * timeout passes while the user is away, the logout finishes the activity and the report is not
 * delivered.
 *
 * Nor is it delivered if [isLocked] at handoff: the lock screen covers the activity, which stays
 * RESUMED, and removes the sheet in a posted transaction, so a report that finishes just before
 * would open the chooser over the PIN screen.
 *
 * @return whether the report was delivered: false if it was built while locked.
 */
internal suspend fun <R> deliverReportWhenResumed(
    lifecycle: Lifecycle,
    autoLogoutHold: AutoLogoutHold,
    isLocked: () -> Boolean,
    build: suspend () -> R,
    deliver: (R) -> Unit
): Boolean {
    val report = try {
        autoLogoutHold.acquire()
        build()
    } finally {
        autoLogoutHold.release()
    }
    return lifecycle.withResumed {
        if (isLocked()) {
            false
        } else {
            deliver(report)
            true
        }
    }
}

/**
 * One report's hold on the application-wide auto-logout timer, which keeps no count of who
 * stopped it: whoever starts it last wins. So each report starts the timer again at most once,
 * and only if it stopped it.
 *
 * A closed sheet's report can still be running (blocking reads do not stop when cancelled), and
 * the user can open another sheet and start a second report meanwhile. The sheet releases its
 * hold when it closes, so the first report's late release cannot restart the timer under the
 * second one.
 */
internal class AutoLogoutHold(
    private val stopTimer: () -> Unit,
    private val startTimer: () -> Unit
) {
    private enum class State { IDLE, HELD, DONE }

    private var state = State.IDLE

    /** Stops the timer, unless this hold was already released or abandoned. */
    fun acquire() {
        if (state == State.IDLE) {
            state = State.HELD
            stopTimer()
        }
    }

    /**
     * Starts the timer again if this hold stopped it; later calls do nothing. A release before
     * [acquire] (the sheet went before its report started) ends the hold too, so the report can
     * no longer stop the timer.
     */
    fun release() {
        when (state) {
            State.HELD -> {
                state = State.DONE
                startTimer()
            }
            State.IDLE -> state = State.DONE
            State.DONE -> Unit
        }
    }

    /**
     * The lock screen owns the timer now: it stopped it and restarts it on unlock. Starting it
     * under the PIN screen would log out again on the next tick, clearing a PIN being typed.
     */
    fun abandon() {
        state = State.DONE
    }
}
