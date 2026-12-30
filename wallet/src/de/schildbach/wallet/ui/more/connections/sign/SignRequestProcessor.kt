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

import de.schildbach.wallet.service.platform.sdk.hexOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What came of a submission. */
sealed class SubmitResult {
    /** [alreadyDone] when the wallet knew before this attempt. */
    data class Confirmed(val transactionId: String, val alreadyDone: Boolean) : SubmitResult()
    data class Pending(val transactionId: String) : SubmitResult()
    object NotSent : SubmitResult()
    object Stale : SubmitResult()
    object InsufficientCredits : SubmitResult()
    data class Rejected(val message: String) : SubmitResult()
}

/** A definite refusal of what [identityId] signed. Nothing can make the same bytes succeed later. */
class Refusal(val identityId: String, val result: SubmitResult)

/** SHA-256 of an unsigned transition, as hex: the key of its stored record. */
internal fun transitionHash(transition: ByteArray): String =
    hexOf(MessageDigest.getInstance("SHA-256").digest(transition))

/**
 * Signs, stores and submits an approved request, in that order, and resumes a stored one.
 *
 * [SignRecordState.SENT] is written before the bytes are handed to the network and is only taken
 * back when the SDK says no copy left the device, so a kill at any point leaves a record that says
 * at least as much as happened. A request with a record is never signed again.
 *
 * The work runs in the application scope: closing the screen must not lose the outcome of a
 * broadcast that already started.
 */
@Singleton
class SignRequestProcessor @Inject constructor(
    private val signer: AppTransitionSigner,
    private val store: SignRecordStore,
    private val history: SignHistory,
    private val analytics: SignAnalytics,
    private val applicationScope: CoroutineScope
) {
    companion object {
        private val log = LoggerFactory.getLogger(SignRequestProcessor::class.java)
    }

    /** One lock per request, so two screens showing the same link cannot both sign or send it. */
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Names this run of the app: the processor lives as long as the process. */
    private val process = UUID.randomUUID().toString()

    internal var clock: () -> Long = System::currentTimeMillis

    /** The record of an earlier approval of [transition], or null. Throws [RecordsUnreadableException]. */
    suspend fun find(scope: SignScope, transition: ByteArray): SignRecord? =
        find(scope, transitionHash(transition))

    private suspend fun find(scope: SignScope, hash: String): SignRecord? = try {
        store.find(scope, hash)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw RecordsUnreadableException(e)
    }

    /** Whether a copy of [record] could have reached a node. */
    fun mayHaveBeenSent(record: SignRecord): Boolean = record.mayHaveBeenSent(process)

    /** How the network refused [transition] earlier in this run of the app, or null. */
    fun refusal(scope: SignScope, transition: ByteArray): Refusal? =
        store.refusal(scope, transitionHash(transition))

    /**
     * Signs [transition] as reviewed and submits it. [topUp], when the balance is too low, pays credits
     * in first, once, for a request that was never signed. [checkBeforeSigning] runs immediately before
     * the signature and refuses by throwing; [checkBeforeStoring] does the same right after it, so a
     * wallet reset or an expiry meanwhile leaves no record behind. [onSigned] is called once the
     * signed bytes are stored. A request that was refused for good is not signed again.
     */
    suspend fun approve(
        scope: SignScope,
        transition: ByteArray,
        review: TransitionReview,
        checkBeforeSigning: suspend () -> Unit,
        checkBeforeStoring: suspend () -> Unit = {},
        onSigned: () -> Unit = {},
        topUp: (suspend () -> Unit)? = null
    ): SubmitResult = exclusively(scope, transitionHash(transition)) { hash ->
        val record = find(scope, hash) ?: run {
            store.refusal(scope, hash)?.let { return@exclusively it.result }
            topUp?.invoke()
            checkBeforeSigning()
            val signed = signer.sign(transition, review)
            checkBeforeStoring()
            store.addIfAbsent(
                SignRecord(
                    scope,
                    hash,
                    review.identityId,
                    signed.transactionId,
                    signed.bytes,
                    SignRecordState.SIGNED,
                    process,
                    clock()
                )
            )
        }
        onSigned()
        submit(record)
    }

    /** Sends the stored bytes of [record] again, after [topUp] if given, or reports what is already known about it. */
    suspend fun resume(
        record: SignRecord,
        topUp: (suspend () -> Unit)? = null
    ): SubmitResult = exclusively(record.scope, record.hash) { hash ->
        // Read again under the lock: the outcome may have been settled, or the wallet reset, meanwhile.
        find(record.scope, hash)?.let {
            if (it.state == SignRecordState.LOW_BALANCE) topUp?.invoke()
            submit(it)
        }
            ?: store.refusal(record.scope, hash)?.result
            // [record] can be older than a send by another screen, so it is no proof that nothing was sent.
            ?: SubmitResult.Pending(record.transactionId)
    }

    /** Nothing was sent now, which settles nothing while an earlier copy may be out. */
    private fun unsent(record: SignRecord, mayHaveBeenSent: Boolean): SubmitResult =
        if (mayHaveBeenSent) SubmitResult.Pending(record.transactionId) else SubmitResult.NotSent

    private suspend fun submit(record: SignRecord): SubmitResult {
        if (record.state == SignRecordState.LANDED) record { addToHistory(record) }
        if (record.state == SignRecordState.LANDED || record.state == SignRecordState.CONFIRMED) {
            return SubmitResult.Confirmed(record.transactionId, alreadyDone = true)
        }
        val mayHaveBeenSent = mayHaveBeenSent(record)
        if (record.state != SignRecordState.SENT) {
            // Nothing is sent without a record that says so.
            val sending = try {
                store.update(record, SignRecordState.SENT, process, clock())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("dashpay sign: could not record the submission: {}", e.javaClass.simpleName)
                null
            }
            if (sending == null) return unsent(record, mayHaveBeenSent)
        }
        val outcome = try {
            signer.submit(record.scope.walletId, record.signedBytes, mayHaveBeenSent)
        } catch (e: Throwable) {
            // A cancellation from inside the SDK is a lost outcome too; only our own ends the work.
            currentCoroutineContext().ensureActive()
            log.warn("dashpay sign: submission failed without an outcome: {}", e.javaClass.simpleName)
            SubmitOutcome.Pending
        }
        log.info("dashpay sign: submission outcome {}", outcome.javaClass.simpleName)
        analytics.result(outcome)
        return settle(record, mayHaveBeenSent, outcome)
    }

    private suspend fun settle(record: SignRecord, mayHaveBeenSent: Boolean, outcome: SubmitOutcome): SubmitResult =
        when (outcome) {
            SubmitOutcome.Confirmed -> {
                record {
                    store.update(record, SignRecordState.LANDED, process, clock())?.let { addToHistory(it) }
                }
                SubmitResult.Confirmed(record.transactionId, alreadyDone = false)
            }
            SubmitOutcome.Pending -> SubmitResult.Pending(record.transactionId)
            SubmitOutcome.NotSent -> {
                if (!mayHaveBeenSent) record { store.update(record, SignRecordState.SIGNED, process, clock()) }
                unsent(record, mayHaveBeenSent)
            }
            SubmitOutcome.Stale -> refused(record, SubmitResult.Stale)
            // The bytes stay: with more credits they can be sent again without a new signature.
            SubmitOutcome.InsufficientCredits -> {
                record { store.update(record, SignRecordState.LOW_BALANCE, process, clock()) }
                SubmitResult.InsufficientCredits
            }
            is SubmitOutcome.Rejected -> refused(record, SubmitResult.Rejected(outcome.message))
        }

    /** A failure leaves the record at [SignRecordState.LANDED], from which reopening the link tries again. */
    private suspend fun addToHistory(record: SignRecord) {
        history.add(record) { store.find(record.scope, record.hash) != null }
        store.update(record, SignRecordState.CONFIRMED, process, clock())
    }

    private suspend fun refused(record: SignRecord, result: SubmitResult): SubmitResult {
        record { store.refuse(record, result) }
        return result
    }

    /**
     * Records a known outcome. A failed write leaves the record at [SignRecordState.SENT], from which
     * reopening the link looks the result up again, so the outcome itself is still reported.
     */
    private suspend fun record(write: suspend () -> Unit) {
        try {
            write()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("dashpay sign: could not record the outcome: {}", e.javaClass.simpleName)
        }
    }

    /** The work on [transition] that a sheet closed meanwhile left running, or null. */
    fun running(scope: SignScope, transition: ByteArray): Deferred<SubmitResult>? =
        running[key(scope, transitionHash(transition))]?.takeIf { it.isActive }

    private val running = ConcurrentHashMap<String, Deferred<SubmitResult>>()

    /** An approved request is being topped up, signed or sent, also after its sheet was closed. */
    val isBusy: Boolean get() = running.values.any { it.isActive }

    private fun key(scope: SignScope, hash: String) = "${scope.chain}/${scope.walletId}/$hash"

    private suspend fun exclusively(
        scope: SignScope,
        hash: String,
        block: suspend (hash: String) -> SubmitResult
    ): SubmitResult {
        val key = key(scope, hash)
        val work = applicationScope.async { locks.getOrPut(key) { Mutex() }.withLock { block(hash) } }
        running[key] = work
        work.invokeOnCompletion { running.remove(key, work) }
        return work.await()
    }
}

/** Without its records the wallet cannot tell whether a request was sent before. */
class RecordsUnreadableException(cause: Exception) : Exception(cause.javaClass.simpleName, cause)
