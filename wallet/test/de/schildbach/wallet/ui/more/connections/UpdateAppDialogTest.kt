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

package de.schildbach.wallet.ui.more.connections

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import de.schildbach.wallet_test.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/** Draws the dialog as the smallest supported screen shows it, 720 x 1280 pixels. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [29], qualifiers = "w360dp-h640dp-xhdpi")
class UpdateAppDialogTest {
    private var controller = Robolectric.buildActivity(ComponentActivity::class.java)

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(FRAME)
    }

    @After
    fun tearDown() {
        controller.close()
        shadowOf(Looper.getMainLooper()).idleFor(FRAME.multipliedBy(2))
    }

    private fun string(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    /** The nodes of the dialog, once it has been drawn. */
    private fun draw(
        fontScale: Float = 1f,
        dark: Boolean = false,
        onOpenStore: () -> Unit = {},
        onDismiss: () -> Unit = {}
    ): List<SemanticsNode> {
        controller.close()
        RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
        RuntimeEnvironment.setFontScale(fontScale)
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        view.setContent { UpdateAppDialog(onOpenStore, onDismiss) }
        controller.get().setContentView(view)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        // The dialog opens during this wait and gets its size in a frame after it.
        val window = ShadowDialog.getLatestDialog().window!!.decorView
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(window.isAttachedToWindow)
        window.draw(Canvas(Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)))
        return window.views().filterIsInstance<RootForTest>().single()
            .semanticsOwner.unmergedRootSemanticsNode.descendants()
    }

    private fun View.views(): List<View> =
        listOf(this) + if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).views() } else emptyList()

    private fun SemanticsNode.descendants(): List<SemanticsNode> = listOf(this) + children.flatMap { it.descendants() }

    private val SemanticsNode.text get() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun List<SemanticsNode>.button(text: Int) = single { node ->
        SemanticsActions.OnClick in node.config && node.descendants().any { it.text == string(text) }
    }

    @Test
    fun `all of it is readable, in light and dark and with the largest text`() {
        val expected = listOf(
            R.string.dash_connect_update_title,
            R.string.dash_connect_update_message,
            R.string.dash_connect_update_open_store,
            R.string.button_not_now
        ).map(::string)
        for (dark in listOf(false, true)) {
            for (fontScale in listOf(1f, 2f)) {
                val nodes = draw(fontScale, dark)
                val texts = nodes.filter { it.text != null }
                assertEquals(expected, texts.map { it.text })
                texts.forEach { node ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
                    assertFalse(node.text, layouts.single().didOverflowHeight)
                }
                // The text may scroll; the buttons are always there.
                for (text in listOf(R.string.dash_connect_update_open_store, R.string.button_not_now)) {
                    val button = nodes.button(text)
                    assertEquals(button.size.height.toFloat(), button.boundsInRoot.height, 1f)
                }
            }
        }
    }

    @Test
    fun `text starts where the icon does, inside the buttons`() {
        val nodes = draw()
        val starts = listOf(R.string.dash_connect_update_title, R.string.dash_connect_update_message)
            .map { id -> nodes.single { it.text == string(id) }.boundsInRoot.left }
        assertEquals(starts[0], starts[1])
        assertTrue(nodes.button(R.string.button_not_now).boundsInRoot.left < starts[0])
    }

    @Test
    fun `each button does its own thing`() {
        var opened = 0
        var dismissed = 0
        val nodes = draw(onOpenStore = { opened++ }, onDismiss = { dismissed++ })
        nodes.button(R.string.dash_connect_update_open_store).config[SemanticsActions.OnClick].action!!()
        assertEquals(1 to 0, opened to dismissed)
        nodes.button(R.string.button_not_now).config[SemanticsActions.OnClick].action!!()
        assertEquals(1 to 1, opened to dismissed)
    }

    private companion object {
        val FRAME: Duration = Duration.ofMillis(16)
    }
}
