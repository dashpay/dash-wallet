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
 * starts again. [BiometricHelper.cancelPending] must end that one too, not only a live prompt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class BiometricHelperCancelTest {
    private val answers = mutableListOf<Pair<String?, Exception?>>()
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val helper = BiometricHelper(RuntimeEnvironment.getApplication(), mockk(relaxed = true)).also {
        val storageField = BiometricHelper::class.java.getDeclaredField("fingerprintStorage")
        val storage = mockk<FingerprintStorage>(relaxed = true) {
            every { createCipher(any()) } returns mockk(relaxed = true)
            every { decipherPassword(any()) } returns "1234"
        }
        storageField.isAccessible = true
        storageField.set(it, storage)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The prompt is up, the activity is left, and the finger is accepted while it is stopped. */
    private fun successWhileStopped() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(KeyguardManager::class.java)).apply {
            setIsDeviceSecure(true)
            setIsKeyguardSecure(true)
        }
        helper.getPassword(controller.get(), false) { password, error -> answers += password to error }
        idle()
        controller.pause().stop()
        @Suppress("UNCHECKED_CAST")
        val type = Class.forName("androidx.biometric.BiometricViewModel") as Class<ViewModel>
        val result = mockk<BiometricPrompt.AuthenticationResult> {
            every { cryptoObject } returns BiometricPrompt.CryptoObject(mockk<Cipher>(relaxed = true))
        }
        ReflectionHelpers.callInstanceMethod<Unit>(
            type,
            ViewModelProvider(controller.get())[type],
            "setAuthenticationResult",
            ClassParameter.from(BiometricPrompt.AuthenticationResult::class.java, result)
        )
        idle()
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
}
