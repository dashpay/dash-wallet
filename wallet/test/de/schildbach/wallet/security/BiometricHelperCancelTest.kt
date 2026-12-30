package de.schildbach.wallet.security

import android.app.Application
import android.app.KeyguardManager
import android.os.Looper
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import javax.crypto.Cipher

/**
 * A biometric success that arrives while the activity is stopped is delivered by androidx when it
 * starts again, to the prompt created last. [BiometricHelper.cancelPending] must end that one too,
 * not only a live prompt, and a newer prompt must not take it for its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class BiometricHelperCancelTest {
    private val answers = mutableListOf<Pair<String?, Exception?>>()
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val ciphers = mutableListOf<Cipher>()
    private val storage = mockk<FingerprintStorage>(relaxed = true) {
        every { createCipher(any()) } answers { mockk<Cipher>(relaxed = true).also { ciphers += it } }
        every { decipherPassword(any()) } returns "1234"
        every { encryptPassword(any(), any()) } returns true
    }
    private val helper = BiometricHelper(RuntimeEnvironment.getApplication(), mockk(relaxed = true)).also {
        val storageField = BiometricHelper::class.java.getDeclaredField("fingerprintStorage")
        storageField.isAccessible = true
        storageField.set(it, storage)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun prompt() = helper.getPassword(controller.get(), false) { password, error ->
        answers += password to error
    }

    /** The finger is accepted by the prompt that was created with [cipher]. */
    private fun accept(cipher: Cipher) {
        @Suppress("UNCHECKED_CAST")
        val type = Class.forName("androidx.biometric.BiometricViewModel") as Class<ViewModel>
        val result = mockk<BiometricPrompt.AuthenticationResult> {
            // A new wrapper of the same cipher, as androidx makes of the framework's result.
            every { cryptoObject } returns BiometricPrompt.CryptoObject(cipher)
        }
        ReflectionHelpers.callInstanceMethod<Unit>(
            type,
            ViewModelProvider(controller.get())[type],
            "setAuthenticationResult",
            ClassParameter.from(BiometricPrompt.AuthenticationResult::class.java, result)
        )
        idle()
    }

    /** The prompt is up, the activity is left, and the finger is accepted while it is stopped. */
    private fun successWhileStopped() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(KeyguardManager::class.java)).apply {
            setIsDeviceSecure(true)
            setIsKeyguardSecure(true)
        }
        prompt()
        idle()
        controller.pause().stop()
        accept(ciphers.single())
        assertEquals("held while stopped", emptyList<Any>(), answers)
    }

    @Test
    fun aSuccessHeldWhileStopped_isDeliveredOnStart() {
        successWhileStopped()

        controller.start()
        idle()

        assertEquals(listOf("1234" to null), answers)
    }

    @Test
    fun aSuccessHeldWhileStopped_isACancellation_onceThePromptWasCancelled() {
        successWhileStopped()

        helper.cancelPending()
        controller.start()
        idle()

        assertEquals(listOf(null to null), answers)
    }

    @Test
    fun aSuccessHeldWhileStopped_isACancellation_forThePromptThatReplacedIt() {
        successWhileStopped()

        // As the auto-logout does while the activity is stopped.
        helper.cancelPending()
        prompt()
        controller.start()
        idle()

        assertEquals(listOf(null to null), answers)
        verify(exactly = 0) { storage.decipherPassword(any()) }
    }

    @Test
    fun aPromptShownOnStart_doesNotTakeAnEarlierSuccess_butStillTakesItsOwn() {
        successWhileStopped()

        // As the lock screen does in the activity's onStart, before the held success arrives.
        helper.cancelPending()
        controller.start()
        prompt()
        idle()
        assertEquals(listOf(null to null), answers)

        accept(ciphers.last())

        assertEquals(listOf(null to null, "1234" to null), answers)
        verify(exactly = 1) { storage.decipherPassword(ciphers.last()) }
    }

    @Test
    fun aPromptAfterARejectedSuccess_works() {
        successWhileStopped()
        helper.cancelPending()
        prompt()
        controller.start()
        idle()
        answers.clear()

        prompt()
        idle()
        accept(ciphers.last())

        assertEquals(listOf("1234" to null), answers)
    }

    @Test
    fun anEnrolment_doesNotTakeAnEarlierSuccess() {
        successWhileStopped()
        val enrolled = mutableListOf<Pair<Boolean, Exception?>>()

        helper.cancelPending()
        helper.savePassword(controller.get(), "1234") { saved, error -> enrolled += saved to error }
        controller.start()
        idle()

        assertEquals(listOf(false to null), enrolled)
        verify(exactly = 0) { storage.encryptPassword(any(), any()) }
    }
}
