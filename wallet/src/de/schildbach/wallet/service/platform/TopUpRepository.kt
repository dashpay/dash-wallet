/*
 * Copyright 2024 Dash Core Group.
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
package de.schildbach.wallet.service.platform

import android.net.Uri
import com.google.common.base.Stopwatch
import com.appsflyer.share.LinkGenerator.ResponseListener
import com.appsflyer.share.ShareInviteHelper
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.DynamicLink
import de.schildbach.wallet.data.InvitationLinkData
import de.schildbach.wallet.data.InviteShareLink
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.dao.InvitationsDao
import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.Invitation
import de.schildbach.wallet.database.entity.TopUp
import de.schildbach.wallet.payments.FundingSelectionLock
import de.schildbach.wallet.payments.PendingDirectPaymentVerifier
import de.schildbach.wallet.payments.WalletWipedException
import de.schildbach.wallet.service.DashSystemService
import de.schildbach.wallet.service.platform.sdk.ContestedUsernameFees
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.service.platform.sdk.SdkTopUpRecoveryService
import de.schildbach.wallet.service.platform.work.ResumeTopUpsOperation
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet_test.BuildConfig
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Context
import org.bitcoinj.core.DumpedPrivateKey
import org.bitcoinj.core.RejectMessage
import org.bitcoinj.core.RejectedTransactionException
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionConfidence
import org.bitcoinj.core.Utils
import org.bitcoinj.evolution.AssetLockTransaction
import org.bitcoinj.quorums.InstantSendLock
import org.bitcoinj.wallet.Wallet
import org.bouncycastle.crypto.params.KeyParameter
import de.schildbach.wallet.data.WalletData
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dashpay.IdentityStatus
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.dpp.toHex
import org.dashj.platform.sdk.platform.Names
import org.slf4j.LoggerFactory
import javax.inject.Inject
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.suspendCancellableCoroutine
import de.schildbach.wallet.ui.dashpay.CreateIdentityService
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.work.SendInviteWorker
import de.schildbach.wallet_test.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.bitcoinj.core.Address
import org.bitcoinj.core.AddressFormatException
import org.bitcoinj.core.InsufficientMoneyException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import java.util.concurrent.TimeUnit
import org.dashj.platform.dapiclient.MaxRetriesReachedException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.coroutines.resume
import androidx.core.net.toUri

/**
 * contains topup related functions that are used by:
 * 1. [CreateIdentityService] to create an identity
 * 2. [checkTopUps] to retry/complete legacy top-ups
 * 3. [SendInviteWorker] to create Invitations (dynamic link)
 */
interface TopUpRepository {
    suspend fun createAssetLockTransaction(
        blockchainIdentity: BlockchainIdentity,
        username: String,
        keyParameter: KeyParameter?
    )

    suspend fun createTopupTransaction(
        blockchainIdentity: BlockchainIdentity,
        topupAmount: Coin,
        keyParameter: KeyParameter?
    ): AssetLockTransaction

    fun obtainAssetLockTransaction(
        blockchainIdentity: BlockchainIdentity,
        invite: InvitationLinkData
    )

    /** sends the transaction and waits for IS or CL */
    suspend fun sendTransaction(cftx: AssetLockTransaction): Boolean

    /** waits for IS or CL */
    suspend fun waitForTransaction(confidence: TransactionConfidence)

    /**
     * top up identity and save topup state to the db
     *
     * @param blockchainIdentity the identity to credit; defaults to [IdentityRepository.blockchainIdentity],
     * which is unset until [IdentityRepository.init]
     * @throws IllegalStateException before saving anything if there is no identity, or it is not
     * registered or has no id
     */
    suspend fun topUpIdentity(
        topupAssetLockTransaction: AssetLockTransaction,
        aesKeyParameter: KeyParameter?,
        blockchainIdentity: BlockchainIdentity? = null
    )

    /**
     * Resumes interrupted top-ups and credits unused registration asset locks.
     *
     * @return false if some of that work was put off, such as a lock too new to credit or a failed
     * lookup, so the caller should run this again; true if there is nothing left to retry now
     */
    suspend fun checkTopUps(aesKeyParameter: KeyParameter?): Boolean

    // invitation related methods
    suspend fun createInviteFundingTransaction(
        blockchainIdentity: BlockchainIdentity,
        fundingAddress: Address,
        keyParameter: KeyParameter?,
        topupAmount: Coin
    ): AssetLockTransaction

    suspend fun updateInvitation(invitation: Invitation)
    suspend fun getInvitation(userId: String): Invitation?

    suspend fun createAppsFlyerLink(
        dashPayProfile: DashPayProfile,
        assetLockTx: AssetLockTransaction,
        aesKeyParameter: KeyParameter
    ): DynamicLink

    /**
     * Wrap an already-built SHIELDED (L2) invitation deep link in the same
     * AppsFlyer OneLink as an L1 invite (H1): OG preview + install redirect,
     * with the raw `dashpay://invite?du=…&osk=…&bh=…` deep link as the
     * `af_dp`. The preview label/avatar are read from the shielded link's own
     * params (the inviter profile the SDK embedded). Throws on generation
     * failure, exactly like [createAppsFlyerLink]; callers fall back to the
     * raw deep link.
     */
    suspend fun createShieldedAppsFlyerLink(
        invitationLinkData: InvitationLinkData
    ): DynamicLink

    suspend fun checkInvites(encryptionKey: KeyParameter?)
    suspend fun updateInvitations()
    fun handleSentAssetLockTransaction(cftx: AssetLockTransaction, blockTimestamp: Long)
    /**
     * validates an invite
     *
     * @return Returns true if it is valid, false if the invite has been used.
     *
     * @throws Exception if the invite is invalid
     */
    fun validateInvitation(invite: InvitationLinkData): Boolean
    fun close()

    fun getAssetLockTransaction(invite: InvitationLinkData): AssetLockTransaction
    suspend fun clearInvitation()
}

class TopUpRepositoryImpl @Inject constructor(
    private val walletApplication: WalletApplication,
    private val walletDataProvider: WalletData,
    private val identityRepository: IdentityRepository,
    private val platformRepo: PlatformRepo,
    private val topUpsDao: TopUpsDao,
    private val dashPayProfileDao: DashPayProfileDao,
    private val invitationsDao: InvitationsDao,
    private val dashPayConfig: DashPayConfig,
    private val dashSystemService: DashSystemService,
    private val sdkTopUpRecoveryService: SdkTopUpRecoveryService,
    private val pendingPaymentVerifier: PendingDirectPaymentVerifier,
    private val dashSdkService: DashSdkService,
    private val fundingSelectionLock: FundingSelectionLock
) : TopUpRepository {
    companion object {
        private val log = LoggerFactory.getLogger(TopUpRepositoryImpl::class.java)
        private const val MIN_DUST_FACTOR = 10L
        private val UNUSED_REGISTRATION_LOCK_MIN_AGE_MS = TimeUnit.HOURS.toMillis(1)
    }

    private val workerJob = Job()
    private var workerScope = CoroutineScope(workerJob + Dispatchers.IO)
    private val platform = platformRepo.platform
    // Read from the current wallet on each use: this is a singleton, and Reset Wallet replaces the wallet in-process.
    private val authExtension: AuthenticationGroupExtension
        get() = walletDataProvider.wallet!!.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) as AuthenticationGroupExtension

    override suspend fun createAssetLockTransaction(
        blockchainIdentity: BlockchainIdentity,
        username: String,
        keyParameter: KeyParameter?
    ) {
        // Before coin selection, not after: restoring locks once a transaction is built does
        // not remove the outpoints it already chose.
        pendingPaymentVerifier.awaitRestored()
        val fee = if (Names.isUsernameContestable(username)) {
            ContestedUsernameFees.resolved(dashSdkService).contested
        } else {
            Constants.DASH_PAY_FEE
        }
        val balance = walletDataProvider.observeTotalBalance().first()
        val emptyWallet = balance == fee ||
                (balance >= fee && balance <= (fee + Transaction.MIN_NONDUST_OUTPUT.multiply(MIN_DUST_FACTOR)))
        Context.propagate(walletDataProvider.wallet!!.context)
        val cftx = blockchainIdentity.createAssetLockTransaction(
            fee,
            keyParameter,
            useCoinJoin = false,
            returnChange = true,
            emptyWallet = emptyWallet
        )
        blockchainIdentity.initializeAssetLockTransaction(cftx)
    }

    override suspend fun createTopupTransaction(
        blockchainIdentity: BlockchainIdentity,
        topupAmount: Coin,
        keyParameter: KeyParameter?
    ): AssetLockTransaction {
        // Before coin selection, not after: restoring locks once a transaction is built does
        // not remove the outpoints it already chose.
        pendingPaymentVerifier.awaitRestored()
        Context.propagate(walletDataProvider.wallet!!.context)
        val balance = walletDataProvider.wallet!!.getBalance(Wallet.BalanceType.ESTIMATED_SPENDABLE)
        val emptyWallet = balance == topupAmount && balance <= (topupAmount + Transaction.MIN_NONDUST_OUTPUT)
        return blockchainIdentity.createTopupFundingTransaction(
            topupAmount,
            keyParameter,
            useCoinJoin = false,
            returnChange = true,
            emptyWallet = emptyWallet
        )
    }

    override fun getAssetLockTransaction(invite: InvitationLinkData): AssetLockTransaction {
        Context.propagate(walletDataProvider.wallet!!.context)
        var cftxData = platform.client.getTransaction(invite.assetLockTx)
        //TODO: remove when iOS uses big endian
        if (cftxData == null)
            cftxData = platform.client.getTransaction(Sha256Hash.wrap(invite.assetLockTx).reversedBytes.toHex())
        val assetLockTx = AssetLockTransaction(platform.params, cftxData!!)
        val privateKey = DumpedPrivateKey.fromBase58(platform.params, invite.privateKey).key
        assetLockTx.addAssetLockPublicKey(privateKey)
        // TODO: when all instantsend locks are deterministic, we don't need the catch block
        if (invite.instantSendLock != "null") {
            val instantSendLock = InstantSendLock(
                platform.params,
                Utils.HEX.decode(invite.instantSendLock),
                InstantSendLock.ISDLOCK_VERSION
            )
            assetLockTx.confidence.setInstantSendLock(instantSendLock)
        }
        return assetLockTx
    }

    override suspend fun clearInvitation() {
        dashPayConfig.set(DashPayConfig.INVITATION_LINK, "")
        dashPayConfig.set(DashPayConfig.INVITATION_FROM_ONBOARDING, false)
    }

    //
    // Step 2 is to obtain the credit funding transaction for invites
    //
    override fun obtainAssetLockTransaction(blockchainIdentity: BlockchainIdentity, invite: InvitationLinkData) {
        Context.propagate(walletDataProvider.wallet!!.context)
        var cftxData = platform.client.getTransaction(invite.assetLockTx)
        //TODO: remove when iOS uses big endian
        if (cftxData == null)
            cftxData = platform.client.getTransaction(Sha256Hash.wrap(invite.assetLockTx).reversedBytes.toHex())
        val assetLockTx = AssetLockTransaction(platform.params, cftxData!!)
        val privateKey = DumpedPrivateKey.fromBase58(platform.params, invite.privateKey).key
        assetLockTx.addAssetLockPublicKey(privateKey)

        // TODO: when all instantsend locks are deterministic, we don't need the catch block
        if (invite.instantSendLock != "null") {
            val instantSendLock = InstantSendLock(
                platform.params,
                Utils.HEX.decode(invite.instantSendLock),
                InstantSendLock.ISDLOCK_VERSION
            )
            assetLockTx.confidence.setInstantSendLock(instantSendLock)
        }
        blockchainIdentity.initializeAssetLockTransaction(assetLockTx)
    }

    /**
     * Send the credit funding transaction and wait for confirmation from other nodes that the
     * transaction was sent.  InstantSendLock, in a block or seen by more than one peer.
     *
     * Exceptions are returned in the case of a reject message (may not be sent with Dash Core 0.16)
     * or in the case of a double spend or some other error.
     *
     * @param cftx The credit funding transaction to send
     * @return True if successful
     */
    override suspend fun sendTransaction(cftx: AssetLockTransaction): Boolean {
        // Backstop for callers that built the transaction elsewhere, such as invite funding.
        pendingPaymentVerifier.awaitRestored()
        log.info("Sending credit funding transaction: ${cftx.txId}")
        return suspendCoroutine { continuation ->
            log.info("adding credit funding transaction listener for ${cftx.txId}")
            cftx.getConfidence(Constants.CONTEXT).addEventListener(object : TransactionConfidence.Listener {
                override fun onConfidenceChanged(confidence: TransactionConfidence?, reason: TransactionConfidence.Listener.ChangeReason?) {
                    log.info("creation: confidence changed: {}", reason)
                    when (reason) {
                        // If this transaction is in a block, then it has been sent successfully
                        TransactionConfidence.Listener.ChangeReason.DEPTH -> {
                            // TODO: a chainlock is needed to accompany the block information
                            // to provide sufficient proof
                            if (confidence!!.depthInBlocks > 1 &&
                                confidence.appearedAtChainHeight < dashSystemService.system.chainLockHandler.bestChainLockBlockHeight) {
                                log.info("credit funding transaction verified with chainlock: ${cftx.txId} and block depth")
                                confidence.removeEventListener(this)
                                continuation.resumeWith(Result.success(true))
                            } else if (confidence.depthInBlocks > 3) {
                                log.info("credit funding transaction verified with block depth")
                                confidence.removeEventListener(this)
                                continuation.resumeWith(Result.success(true))
                            }
                        }
                        // If this transaction is InstantSend Locked, then it has been sent successfully
                        TransactionConfidence.Listener.ChangeReason.IX_TYPE -> {
                            // TODO: allow for received (IX_REQUEST) instantsend locks
                            // until the bug related to instantsend lock verification is fixed.
                            if (confidence!!.isTransactionLocked || confidence.ixType == TransactionConfidence.IXType.IX_REQUEST) {
                                log.info("credit funding transaction verified with instantsend: ${cftx.txId}")
                                confidence.removeEventListener(this)
                                continuation.resumeWith(Result.success(true))
                            }
                        }

                        TransactionConfidence.Listener.ChangeReason.CHAIN_LOCKED -> {
                            if (confidence!!.isChainLocked) {
                                log.info("credit funding transaction verified with chainlock: ${cftx.txId}")
                                confidence.removeEventListener(this)
                                continuation.resumeWith(Result.success(true))
                            }
                        }
                        TransactionConfidence.Listener.ChangeReason.SEEN_PEERS -> {
                            // If this transaction has been seen by more than 1 peer,
                            // then it has been sent successfully.  However,
                            // being seen by other peers is no longer sufficient proof
                        }
                        // If this transaction was rejected, then it was not sent successfully
                        TransactionConfidence.Listener.ChangeReason.REJECT -> {
                            if (confidence!!.hasRejections() && confidence.rejections.size >= 1) {
                                confidence.removeEventListener(this)
                                log.info("Error sending ${cftx.txId}: ${confidence.rejectedTransactionException.rejectMessage.reasonString}")
                                continuation.resumeWithException(confidence.rejectedTransactionException)
                            }
                        }
                        TransactionConfidence.Listener.ChangeReason.TYPE -> {
                            if (confidence!!.hasErrors()) {
                                confidence.removeEventListener(this)
                                val code = when (confidence.confidenceType) {
                                    TransactionConfidence.ConfidenceType.DEAD -> RejectMessage.RejectCode.INVALID
                                    TransactionConfidence.ConfidenceType.IN_CONFLICT -> RejectMessage.RejectCode.DUPLICATE
                                    else -> RejectMessage.RejectCode.OTHER
                                }
                                val rejectMessage = RejectMessage(Constants.NETWORK_PARAMETERS, code, confidence.transactionHash,
                                    "Credit funding transaction is dead or double-spent", "cftx-dead-or-double-spent")
                                log.info("Error sending ${cftx.txId}: ${rejectMessage.reasonString}")
                                continuation.resumeWithException(RejectedTransactionException(cftx, rejectMessage))
                            }
                        }
                        else -> {
                            // ignore
                        }
                    }
                }
            })
            walletApplication.broadcastTransaction(cftx)
        }
    }

    private suspend fun addTopUp(txId: Sha256Hash, identityId: String): TopUp {
        val topUp = TopUp(txId, identityId)
        topUpsDao.insert(topUp)
        return topUp
    }

    override suspend fun topUpIdentity(
        topUpTx: AssetLockTransaction,
        aesKeyParameter: KeyParameter?,
        blockchainIdentity: BlockchainIdentity?
    ) {
        val identity = blockchainIdentity ?: checkNotNull(identityRepository.blockchainIdentity) {
            "No identity to top up with ${topUpTx.txId}"
        }
        val identityId = registeredIdentityId(identity, topUpTx)
        // Funding runs outside SendCoinsTaskRunner, so it needs the same barrier: after a restart
        // the input locks of an uncertain payment live only in memory until they are restored.
        pendingPaymentVerifier.awaitRestored()
        val topUp = topUpsDao.getByTxId(topUpTx.txId) ?: addTopUp(topUpTx.txId, identityId)
        Context.propagate(walletDataProvider.wallet!!.context)
        val confidence = topUpTx.getConfidence(walletDataProvider.wallet!!.context)
        log.info("topup tx confidence: {}", confidence)
        updateConfidence(confidence)
        val wasTxSent = confidence.isChainLocked ||
            confidence.isTransactionLocked ||
                confidence.confidenceType == TransactionConfidence.ConfidenceType.BUILDING ||
            confidence.numBroadcastPeers() > 0

        if (!wasTxSent) {
            sendTransaction(topUpTx)
        } else {
            // wait for IX Lock or mining if the TX has been sent
            // the transaction was probably sent previously
            waitForTransaction(confidence)
        }
        val status = when (confidence.confidenceType) {
            TransactionConfidence.ConfidenceType.BUILDING -> "mined in block ${confidence.appearedAtChainHeight}"
            TransactionConfidence.ConfidenceType.PENDING -> "broadcast tx to ${confidence.numBroadcastPeers()} peers"
            else -> confidence.toString()
        }
        log.info("topup tx sent: {}; tx = {}", status, topUpTx.txId)
        try {
            identity.topUp(
                topUpTx,
                aesKeyParameter,
                useISLock = true,
                waitForChainlock = true
            )
            log.info("topup success: {}", topUpTx.txId)
            topUpsDao.insert(topUp.copy(toUserId = identityId, creditedAt = System.currentTimeMillis()))
        } catch (e: Exception) {
            if (isAlreadyUsed(e)) {
                topUpsDao.insert(topUp.copy(creditedAt = System.currentTimeMillis()))
                log.info("topup success, already submitted: {}", topUpTx.txId)
            } else {
                throw e
            }
        }
    }

    private fun registeredIdentityId(identity: BlockchainIdentity, topUpTx: AssetLockTransaction): String {
        check(identity.registrationStatus == IdentityStatus.REGISTERED) {
            "Identity is ${identity.registrationStatus}, not topping up with ${topUpTx.txId}"
        }
        return checkNotNull(identity.uniqueIdStringOrNull()) {
            "Identity has no id, not topping up with ${topUpTx.txId}"
        }
    }

    private fun isAlreadyUsed(e: Exception): Boolean {
        val regex = Regex(""".*Asset lock transaction [a-fA-F0-9]{64} output \d+ already completely used""")
        return e.message?.let { regex.matches(it) || it.contains("Object already exists: state transition already in chain") } == true
    }

    /**
     * Tops up [identity] with a mined registration lock found by [creditUnusedRegistrationLocks], using a
     * chain asset lock proof at [chainLockedHeight]. The height is used for this attempt only and the
     * wallet's copy of the transaction is left untouched. No top-up is recorded until Platform accepts it,
     * and a rejection as already used is not taken as proof of a credit.
     */
    private suspend fun creditRegistrationLock(
        lock: AssetLockTransaction,
        aesKeyParameter: KeyParameter?,
        identity: BlockchainIdentity,
        chainLockedHeight: Int
    ) {
        val identityId = registeredIdentityId(identity, lock)
        val assetLockKey = lock.assetLockPublicKey.let { if (it.isEncrypted) it.decrypt(aesKeyParameter) else it }
        val platformIdentity = checkNotNull(identity.identity) { "Identity has no Platform record, not topping up with ${lock.txId}" }
        // The Core lookup before this blocks without checking cancellation: a sweep cancelled meanwhile,
        // such as by a wallet reset, must not spend the lock with no one left to record the credit.
        currentCoroutineContext().ensureActive()
        val credits = try {
            identity.platform.identities.topUp(platformIdentity, 0, lock, chainLockedHeight.toLong(), assetLockKey)
        } catch (e: Exception) {
            if (isAlreadyUsed(e)) {
                log.info("asset lock {} is already used; not recording a credit without proof", lock.txId)
                return
            }
            throw e
        }
        identity.creditBalance = Coin.valueOf(credits / 1000)
        log.info("topup success: {}", lock.txId)
        // Platform has spent the lock: record it even if the sweep was cancelled while it was submitting.
        withContext(NonCancellable) {
            val topUp = topUpsDao.getByTxId(lock.txId) ?: TopUp(lock.txId, identityId)
            topUpsDao.insert(topUp.copy(toUserId = identityId, creditedAt = System.currentTimeMillis()))
        }
        // A cancelled sweep must not return as if it finished, or its caller would mark top-ups checked.
        currentCoroutineContext().ensureActive()
    }

    private suspend fun updateConfidence(confidence: TransactionConfidence) {
        try {
            if (confidence.confidenceType == TransactionConfidence.ConfidenceType.UNKNOWN) {
                platform.client.getTransactionKotlin(confidence.transactionHash.toString())?.let { txInfo ->
                    if (txInfo.height > 0) {
                        confidence.confidenceType = TransactionConfidence.ConfidenceType.BUILDING
                        confidence.appearedAtChainHeight = txInfo.height
                    }
                    if (txInfo.isChainLocked) {
                        confidence.setChainLock(true)
                    }
                    if (txInfo.isInstantLocked) {
                        confidence.ixType = TransactionConfidence.IXType.IX_LOCKED
                    }
                }
            }
        } catch (e: Exception) {
            log.warn("error updating confidence using platform:", e)
        }
    }

    /**
     * The height at which Platform's Core reports [txId] mined and chain locked, or null if it does not.
     * dashj stops syncing at the SDK cutover, so its copy of the transaction can be stale either way.
     */
    private fun chainLockedHeight(txId: Sha256Hash): Int? {
        val txInfo = platform.client.getTransactionKotlin(txId.toString()) ?: return null
        return txInfo.height.takeIf { it > 0 && txInfo.isChainLocked }
    }

    override suspend fun waitForTransaction(confidence: TransactionConfidence) {
        // Check if transaction is already confirmed before waiting
        if (confidence.isTransactionLocked ||
            confidence.confidenceType == TransactionConfidence.ConfidenceType.BUILDING ||
            confidence.isChainLocked) {
            log.info("topup: transaction already confirmed, no need to wait")
            return
        }

        // Only wait if transaction is pending and has been broadcast
        if (confidence.numBroadcastPeers() > 0 && confidence.confidenceType == TransactionConfidence.ConfidenceType.PENDING) {
            try {
                withTimeout(TimeUnit.MINUTES.toMillis(5)) { // Increased timeout to 5 minutes
                    suspendCancellableCoroutine { continuation ->
                        // Check again if transaction got confirmed while setting up the listener
                        log.info("wait for credit funding transaction: ${confidence.transactionHash}")
                        if (confidence.isTransactionLocked ||
                            confidence.confidenceType == TransactionConfidence.ConfidenceType.BUILDING ||
                            confidence.isChainLocked) {
                            log.info("wait: transaction confirmed during listener setup")
                            continuation.resumeWith(Result.success(Unit))
                            return@suspendCancellableCoroutine
                        }

                        val listener = object : TransactionConfidence.Listener {
                            override fun onConfidenceChanged(
                                confidence: TransactionConfidence?,
                                reason: TransactionConfidence.Listener.ChangeReason?
                            ) {
                                when (reason) {
                                    TransactionConfidence.Listener.ChangeReason.IX_TYPE -> {
                                        if (confidence!!.isTransactionLocked || confidence.ixType == TransactionConfidence.IXType.IX_REQUEST) {
                                            log.info("wait: observe ISLock")
                                            confidence.removeEventListener(this)
                                            continuation.resumeWith(Result.success(Unit))
                                        }
                                    }

                                    TransactionConfidence.Listener.ChangeReason.DEPTH -> {
                                        if (confidence!!.depthInBlocks > 1 &&
                                            confidence.appearedAtChainHeight < dashSystemService.system.chainLockHandler.bestChainLockBlockHeight) {
                                            log.info("credit funding transaction verified with chainlock: ${confidence.transactionHash} and block depth")
                                            confidence.removeEventListener(this)
                                            continuation.resumeWith(Result.success(Unit))
                                        } else if (confidence.depthInBlocks > 3) {
                                            log.info("credit funding transaction verified with block depth")
                                            confidence.removeEventListener(this)
                                            continuation.resumeWith(Result.success(Unit))
                                        }
                                    }
                                    TransactionConfidence.Listener.ChangeReason.CHAIN_LOCKED -> {
                                        if (confidence!!.confidenceType == TransactionConfidence.ConfidenceType.BUILDING || confidence.isChainLocked) {
                                            log.info("topup: observe block or chainlock")
                                            confidence.removeEventListener(this)
                                            continuation.resumeWith(Result.success(Unit))
                                        }
                                    }

                                    else -> { /* ignore */
                                    }
                                }
                            }
                        }

                        // Register cancellation handler to clean up listener
                        continuation.invokeOnCancellation {
                            confidence.removeEventListener(listener)
                            log.info("topup: listener removed due to cancellation")
                        }

                        confidence.addEventListener(listener)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                // Timeout reached, continue with execution
                log.info("topup: timeout waiting for transaction confirmation after 5 minutes, continuing...")
            }
        } else {
            log.info("topup: transaction not broadcast or not pending, skipping wait")
        }
    }


    /**
     * Phase 2/3 (MO-998): the legacy dashj retry loops are DELETED — the
     * SDK's tracked-lock queue is the only top-up retry system, apart from
     * [creditUnusedRegistrationLocks]. Uncredited dashj-era top-ups from
     * before the migration are NOT retried by the app anymore; they
     * become recoverable again when the SDK gains chain rediscovery of
     * asset locks (the pending platform change), at which point they
     * surface on the recovery queue below like any
     * interrupted SDK top-up. Funds are never lost in the interim — the
     * locks sit on chain, claimable by this wallet's keys.
     */
    override suspend fun checkTopUps(aesKeyParameter: KeyParameter?): Boolean {
        val drainChecked = try {
            if (sdkTopUpRecoveryService.hasPendingTopUpLocks()) {
                ResumeTopUpsOperation(walletApplication).enqueue()
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("failed to check/enqueue the SDK top-up drain", e)
            false
        }
        val locksSettled = creditUnusedRegistrationLocks(aesKeyParameter)
        return drainChecked && locksSettled
    }

    /**
     * Credits the wallet's identity with mined registration asset locks that never registered an
     * identity, such as the one left when identity creation adopted an existing identity and then
     * failed. Platform accepts each asset lock once; a lock it reports as already used is left as it
     * was and tried again on a later launch, because that rejection does not prove which identity it
     * credited. Remove this once the Platform wallet SDK can apply an unused registration lock to an existing
     * identity itself; rediscovering the lock alone is not enough.
     */
    /** @return false if a lock was put off (too new, not yet chain locked, or a failed step), so retry */
    private suspend fun creditUnusedRegistrationLocks(aesKeyParameter: KeyParameter?): Boolean {
        // Under a funding hold, like every other spend: Reset Wallet refuses it once begun, cancels it
        // while it runs (so the check before submitting stops it), and waits for a submission under way.
        return try {
            fundingSelectionLock.withShared {
                creditUnusedRegistrationLocksHeld(aesKeyParameter).also {
                    // withShared keeps a block's result even if a wipe cancelled it; a cancelled sweep must not.
                    currentCoroutineContext().ensureActive()
                }
            }
        } catch (e: WalletWipedException) {
            log.info("wallet reset under way; not crediting registration asset locks")
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private suspend fun creditUnusedRegistrationLocksHeld(aesKeyParameter: KeyParameter?): Boolean {
        // The wallet in use now, not one cached by this singleton: Reset Wallet replaces it in-process.
        val wallet = walletDataProvider.wallet
        val locks = try {
            checkNotNull(wallet?.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) as? AuthenticationGroupExtension) {
                "no wallet authentication extension"
            }.identityFundingTransactions.toList()
        } catch (e: Exception) {
            log.warn("failed to list registration asset locks", e)
            return false
        }
        if (wallet == null) return false
        // An identity still being created or recovered is not ready to credit yet: ask to be run again,
        // since nothing else clears the caller's once-per-session latch when it becomes ready.
        val identity = identityRepository.blockchainIdentity ?: return false
        if (identity.registrationStatus != IdentityStatus.REGISTERED || identity.identity == null) return false
        val ownId = runCatching { identity.uniqueId }.getOrNull() ?: return false
        val context = wallet.context
        Context.propagate(context)
        val settledBefore = System.currentTimeMillis() - UNUSED_REGISTRATION_LOCK_MIN_AGE_MS
        var allSettled = true
        for (lock in locks) {
            try {
                currentCoroutineContext().ensureActive()
                if (lock.identityId == ownId) continue
                val updatedAt = wallet.getTransaction(lock.txId)?.updateTime?.time ?: 0L
                // Without the wallet's record or its time the lock's age is unknown: put it off, not drop it.
                if (updatedAt == 0L || updatedAt > settledBefore) {
                    allSettled = false
                    continue
                }
                if (topUpsDao.getByTxId(lock.txId)?.used() == true) continue
                if (platform.getIdentity(Identifier.from(lock.identityId)) != null) continue
                val height = chainLockedHeight(lock.txId)
                if (height == null) {
                    allSettled = false
                    continue
                }
                log.info("crediting unused registration asset lock {} to {}", lock.txId, identity.uniqueIdString)
                creditRegistrationLock(lock, aesKeyParameter, identity, height)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("failed to credit registration asset lock {}", lock.txId, e)
                allSettled = false
            }
        }
        return allSettled
    }

    override suspend fun createInviteFundingTransaction(
        blockchainIdentity: BlockchainIdentity,
        fundingAddress: Address,
        keyParameter: KeyParameter?,
        topupAmount: Coin
    ): AssetLockTransaction {
        // Before coin selection, not after: restoring locks once a transaction is built does
        // not remove the outpoints it already chose.
        pendingPaymentVerifier.awaitRestored()
        // dashj Context does not work with coroutines well, so we need to call Context.propogate
        // in each suspend method that uses the dashj Context
        Context.propagate(walletApplication.wallet!!.context)
        log.info("createInviteFundingTransactionAsync prop context")
        val balance = walletApplication.wallet!!.getBalance(Wallet.BalanceType.ESTIMATED_SPENDABLE)
        val emptyWallet = balance == topupAmount && balance <= (topupAmount + Transaction.MIN_NONDUST_OUTPUT)

        val cftx = blockchainIdentity.createInviteFundingTransaction(
            topupAmount,
            keyParameter,
            useCoinJoin = false,
            returnChange = true,
            emptyWallet = emptyWallet
        )
        val invitation = Invitation(
            fundingAddress.toBase58(),
            cftx.identityId.toStringBase58(),
            cftx.txId,
            System.currentTimeMillis()
        )
        // update database
        updateInvitation(invitation)

        sendTransaction(cftx)
        // update database
        updateInvitation(invitation.copy(sentAt = System.currentTimeMillis()))
        return cftx
    }

    override suspend fun updateInvitation(invitation: Invitation) {
        invitationsDao.insert(invitation)
    }

    override suspend fun getInvitation(userId: String): Invitation? {
        return invitationsDao.loadByUserId(userId)
    }

    override suspend fun createAppsFlyerLink(
        dashPayProfile: DashPayProfile,
        assetLockTx: AssetLockTransaction,
        aesKeyParameter: KeyParameter
    ): DynamicLink {
        log.info("creating AppsFlyer link for invitation")
        // dashj Context does not work with coroutines well, so we need to call Context.propogate
        // in each suspend method that uses the dashj Context
        Context.propagate(walletDataProvider.wallet!!.context)
        val username = dashPayProfile.username
        // The link builder percent-encodes every parameter once. Pre-encoding the avatar URL here
        // produced a double-encoded `avatar-url` that only Android knew how to undo; the iOS wallet
        // (platform SDK parser) decodes once and showed a broken avatar.
        val invitationLinkData = InvitationLinkData.create(username, dashPayProfile.displayName, dashPayProfile.avatarUrl, assetLockTx, aesKeyParameter)

        return generateInviteOneLink(invitationLinkData, dashPayProfile.nameLabel, dashPayProfile.avatarUrl)
    }

    override suspend fun createShieldedAppsFlyerLink(
        invitationLinkData: InvitationLinkData
    ): DynamicLink {
        log.info("creating AppsFlyer OneLink for a shielded invitation")
        // The shielded link already carries the inviter's preview label/avatar
        // (the SDK embedded them); there is no L1 asset-lock tx to build from.
        return generateInviteOneLink(
            invitationLinkData,
            invitationLinkData.displayName,
            invitationLinkData.avatarUrl
        )
    }

    /**
     * Core AppsFlyer OneLink generation shared by the L1 and shielded invite
     * paths (H1): wraps [invitationLinkData]'s raw deep link as the OneLink's
     * `af_dp`, and attaches the OG preview ([nameLabel] + [avatarUrl] image).
     * Bridges the async [ResponseListener] with [suspendCoroutine] as the L1
     * path always has; [onResponseError] surfaces as an exception the caller
     * handles (fall back to the raw deep link).
     */
    private suspend fun generateInviteOneLink(
        invitationLinkData: InvitationLinkData,
        nameLabel: String,
        avatarUrl: String
    ): DynamicLink {
        val avatarUrlEncoded = URLEncoder.encode(avatarUrl, StandardCharsets.UTF_8.displayName())
        return suspendCoroutine { continuation ->
            val linkGenerator = ShareInviteHelper.generateInviteUrl(walletApplication)
            linkGenerator.setBaseDeeplink(invitationLinkData.link.toString())
            linkGenerator.setChannel("invitation")
            linkGenerator.setReferrerUID(UUID.randomUUID().toString())
            linkGenerator.setCampaign("dashpay_invitation")
            linkGenerator.setBrandDomain(BuildConfig.APPSFLYER_BRAND_DOMAIN)
            val title = walletApplication.getString(R.string.invitation_preview_title)
            val nameLabelEncoded = URLEncoder.encode(nameLabel, StandardCharsets.UTF_8.displayName())
            val imageUrl = "https://invitations.dashpay.io/fun/invite-preview?display-name=$nameLabelEncoded&avatar-url=$avatarUrlEncoded".toUri()
            val description = walletApplication.getString(R.string.invitation_preview_message, nameLabel)

            linkGenerator.addParameters(
                mapOf(
                    "af_og_title" to title,
                    "af_og_description" to description,
                    "af_og_image" to imageUrl.toString()
                )
            )
            // The long link is built locally from the SDK's stored template settings; it does not
            // depend on the short-link request below. A short OneLink carries no `af_dp`, and the
            // iOS wallet has no AppsFlyer SDK to resolve it, so the link we share is always the long
            // one. See InviteShareLink for the host/path fix-ups.
            val longLink = linkGenerator.generateLink()
            val shareLink = InviteShareLink.from(longLink, BuildConfig.APPSFLYER_BRAND_DOMAIN)
            // The links carry the invitation's bearer key (`pk` / `osk`), so only their shape is
            // logged: the SDK's host (tells whether the template was resolved) and the length.
            log.info(
                "AppsFlyer share link: host {} -> {}, {} chars",
                longLink.toUri().host,
                shareLink.toUri().host,
                shareLink.length
            )

            linkGenerator.generateLink(walletApplication, object : ResponseListener {
                override fun onResponse(link: String?) {
                    // `link` is AppsFlyer's answer: a short OneLink when the server accepted the
                    // request, or the long link again when it did not.
                    log.info("AppsFlyer link generated, short link returned: {}", link != null && link != longLink)
                    continuation.resume(
                        DynamicLink(
                            shareLink,
                            link ?: longLink,
                            invitationLinkData.link.toString(),
                            DynamicLink.AppsFlyer
                        )
                    )
                }

                override fun onResponseError(error: String?) {
                    // Only the short link failed; the funding transaction is already sent, so hand
                    // back the long link rather than failing the invite.
                    log.warn("AppsFlyer short link failed, sharing the long link: {}", error)
                    continuation.resume(
                        DynamicLink(
                            shareLink,
                            longLink,
                            invitationLinkData.link.toString(),
                            DynamicLink.AppsFlyer
                        )
                    )
                }
            })
        }
    }

    private var checkedPreviousInvitations = false

    override suspend fun checkInvites(encryptionKey: KeyParameter?) {
        try {
            if (!checkedPreviousInvitations && encryptionKey != null) {
                // get a list of all invite funding transactions
                val fundingTxes = authExtension.invitationFundingTransactions.associateBy { it.txId }.toMutableMap()
                // get a list of all created invites from the DB
                val invitations = invitationsDao.loadAll()
                // x-ref them and finish the ones that are not completed
                invitations.forEach { invitation ->
                    if (invitation.dynamicLink != null) {
                        fundingTxes.remove(invitation.txid)
                    } else {
                        // TODO: should we fix the link now or let the user do it
                        val dashPayProfile = identityRepository.getLocalUserProfile()
                        val assetLockTx = fundingTxes[invitation.txid]
                        if (assetLockTx != null) {
                            val appsFlyerLink = createAppsFlyerLink(dashPayProfile!!, assetLockTx, encryptionKey)
                            updateInvitation(
                                invitation.copy(
                                    shortDynamicLink = appsFlyerLink.shortLink,
                                    dynamicLink = appsFlyerLink.link
                                )
                            )
                            fundingTxes.remove(invitation.txid)
                        }
                    }
                }
                // look at remaining fundingTxes
                fundingTxes.forEach { (_, assetLockTx) ->
                    val fundingAddress = Address.fromKey(Constants.NETWORK_PARAMETERS, assetLockTx.assetLockPublicKey)
                    val invitation = Invitation(
                        fundingAddress.toBase58(),
                        assetLockTx.identityId.toStringBase58(),
                        assetLockTx.txId,
                        assetLockTx.updateTime.time,
                        "",
                        assetLockTx.updateTime.time
                    )
                    updateInvitation(invitation)
                    // TODO: should we recreate the links or have the user do it?
//            val dynamicLink = createDynamicLink(dashPayProfile!!, assetLockTx, encryptionKey)
//            val shortDynamicLink = buildShortDynamicLink(dynamicLink)
//            platformRepo.updateInvitation(
//                invitation.copy(
//                    shortDynamicLink = shortDynamicLink.shortLink.toString(),
//                    dynamicLink = dynamicLink.uri.toString()
//                )
//            )
                }
            }
        } finally {
            checkedPreviousInvitations = true
        }
    }

    /**
     * Updates invitation status
     */
    override suspend fun updateInvitations() {
        val invitations = invitationsDao.loadAll()
        for (invitation in invitations) {
            if (invitation.acceptedAt == 0L) {
                // Tolerant fetch: the invited identity may carry contract-bound
                // keys whose shape the legacy CBOR cache cannot serialize.
                val identity = platform.getIdentity(invitation.userId)
                if (identity != null) {
                    platformRepo.updateDashPayProfile(identity.id.toString())
                    updateInvitation(
                        invitation.copy(
                            acceptedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
    }

    override fun handleSentAssetLockTransaction(cftx: AssetLockTransaction, blockTimestamp: Long) {
        val extension = authExtension

        if (identityRepository.hasBlockchainIdentity) {
            workerScope.launch(Dispatchers.IO) {
                // Context.getOrCreate(platform.params)
                val inviteKey = extension.invitationFundingKeyChain.findKeyFromPubHash(cftx.assetLockPublicKeyId.bytes)
                val isInvite = inviteKey != null
                val isTopup = extension.identityTopupKeyChain.findKeyFromPubHash(cftx.assetLockPublicKeyId.bytes) != null
                val isIdentity = extension.identityFundingKeyChain.findKeyFromPubHash(cftx.assetLockPublicKeyId.bytes) != null
                val identityId = cftx.identityId.toStringBase58()
                if (isInvite && !isTopup && !isIdentity && invitationsDao.loadByUserId(identityId) == null) {
                    // this is not in our database
                    var invite = Invitation(
                        Address.fromKey(Constants.NETWORK_PARAMETERS, inviteKey).toBase58(),
                        identityId,
                        cftx.txId,
                        blockTimestamp,
                        "",
                        blockTimestamp,
                        0
                    )

                    // profile information here
                    try {
                        if (platformRepo.updateDashPayProfile(identityId)) {
                            val profile = dashPayProfileDao.loadByUserId(identityId)
                            invite = invite.copy(acceptedAt = profile?.createdAt ?: -1) // it was accepted in the past, use profile creation as the default
                        }
                    } catch (e: NullPointerException) {
                        // swallow, the identity was not found for this invite
                        log.error("NullPointerException encountered while updating DashPayProfile", e)
                    } catch (e: MaxRetriesReachedException) {
                        // swallow, the profile could not be retrieved
                        // the invite status update function should be able to try again
                        log.error("MaxRetriesReachedException encountered while updating DashPayProfile", e)
                    }
                    invitationsDao.insert(invite)
                }
            }
        }
    }

    private fun getAssetLockTransaction(txId: String): ByteArray? {
        for (attempt in 0..10) {
            val txByteArray = platform.client.getTransaction(txId)
            if (txByteArray != null) {
                return txByteArray
            }
        }
        log.info("cannot find asset lock transaction: $txId")
        return null
    }


    /**
     * validates an invite
     *
     * @return Returns true if it is valid, false if the invite has been used.
     *
     * @throws Exception if the invite is invalid
     */

    override fun validateInvitation(invite: InvitationLinkData): Boolean {
        // Shielded (L2) invites carry a one-time Orchard key (osk), not an L1 asset-lock tx,
        // so there is nothing on L1 to validate here — touching invite.assetLockTx would NPE.
        // The funding note is verified at claim time by shieldedIdentityCreateFromOneTimeKey
        // (createIdentityFromInvitation), which reports NotBroadcast if the note is missing or
        // already spent. The link was already checked well-formed by isValidShielded, so treat
        // it as valid here and let the claim flow do the real work.
        if (invite.isShielded) {
            log.info("validateInvitation: shielded invite — deferring funds check to claim")
            return true
        }
        val stopWatch = Stopwatch.createStarted()
        var tx = getAssetLockTransaction(invite.assetLockTx)
        log.info("validateInvitation: obtaining transaction info for invite took $stopWatch")
        // TODO: remove when iOS uses big endian
        if (tx == null) {
            tx = getAssetLockTransaction(Sha256Hash.wrap(invite.assetLockTx).reversedBytes.toHex())
        }
        if (tx != null) {
            val cfTx = AssetLockTransaction(Constants.NETWORK_PARAMETERS, tx)
            // Tolerant fetch: the claimed identity may carry contract-bound keys
            // whose shape the legacy CBOR cache cannot serialize.
            val identity = platform.getIdentity(cfTx.identityId.toStringBase58())
            if (identity == null) {
                // determine if the invite has enough credits
                if (cfTx.lockedOutput.value < Constants.DASH_PAY_INVITE_MIN) {
                    val reason = "Invite does not have enough credits ${cfTx.lockedOutput.value} < ${Constants.DASH_PAY_INVITE_MIN}"
                    log.warn(reason)
                    log.info("validateInvitation took $stopWatch")
                    throw InsufficientMoneyException(cfTx.lockedOutput.value, reason)
                }
                return try {
                    DumpedPrivateKey.fromBase58(Constants.NETWORK_PARAMETERS, invite.privateKey)
                    // TODO: when all instantsend locks are deterministic, we don't need the catch block
                    if (invite.instantSendLock != "null") {
                        try {
                            InstantSendLock(
                                Constants.NETWORK_PARAMETERS,
                                Utils.HEX.decode(invite.instantSendLock),
                                InstantSendLock.ISDLOCK_VERSION
                            )
                        } catch (e: Exception) {
                            InstantSendLock(
                                Constants.NETWORK_PARAMETERS,
                                Utils.HEX.decode(invite.instantSendLock),
                                InstantSendLock.ISLOCK_VERSION
                            )
                        }
                    } else {
                        log.info("Invite doesn't have InstantSendLock")
                    }
                    log.info("Invite is valid and took $stopWatch")
                    true
                } catch (e: AddressFormatException.WrongNetwork) {
                    log.warn("Invite has private key from wrong network: $e and took $stopWatch")
                    throw e
                } catch (e: AddressFormatException) {
                    log.warn("Invite has invalid private key: $e and took $stopWatch")
                    throw e
                } catch (e: Exception) {
                    log.warn("Invite has invalid instantSendLock: $e and took $stopWatch")
                    throw e
                }
            } else {
                log.warn("Invitation has been used: ${identity.id} and took $stopWatch")
                return false
            }
        }
        log.warn("Invitation uses an invalid transaction ${invite.assetLockTx} and took $stopWatch")
        throw IllegalArgumentException("Invitation uses an invalid transaction ${invite.assetLockTx}")
    }

    override fun close() {
        workerScope.cancel()
    }
}
