package me.proton.sync.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The sign-in screen scrolls (2.2.3). At font scale 1.3 and above, in landscape or with the keyboard up its content is
 * taller than the screen, and View sync logs (before any account exists the only way to the logs) and the version were
 * cut off. The root takes the system bars and the keyboard as padding, like every screen, and holds one NestedScrollView
 * without padding of its own: it ignores that padding when it scrolls a focused field into view, and only a change of
 * its own height (the root's keyboard padding) makes it do so. fillViewport keeps a short screen as it was.
 * Read from the app's own layout, manifest and source.
 */
class LoginLayoutTest {

    private fun children(e: Element): List<Element> =
        (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<Element>()

    private fun descendants(e: Element): List<Element> = children(e).flatMap { listOf(it) + descendants(it) }

    private fun parse(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(path)).documentElement

    private val root: Element by lazy { parse("src/main/res/layout/activity_login.xml") }

    private val activity: String by lazy {
        File("src/main/java/me/proton/sync/account/LoginActivity.kt").readText().replace("\r\n", "\n")
    }

    /** [text] without its comment lines, and every run of white space as one space. */
    private fun code(text: String): String =
        text.lines().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString(" ") { it.substringBefore(" // ").trim() }

    /** The view ids LoginActivity reaches through its binding, as layout ids (btnViewLogs is btn_view_logs). */
    private fun boundIds(source: String): Set<String> {
        val ids = mutableSetOf<String>()
        var at = source.indexOf("binding.")
        while (at >= 0) {
            val name = source.substring(at + "binding.".length).takeWhile { it.isLetterOrDigit() }
            // Not the package in an import (me.proton.sync.databinding.ActivityLoginBinding).
            val own = at == 0 || !(source[at - 1].isLetterOrDigit() || source[at - 1] == '.')
            if (own && name.isNotEmpty() && name != "root") {
                ids += name.map { if (it.isUpperCase()) "_" + it.lowercaseChar() else it.toString() }.joinToString("")
            }
            at = source.indexOf("binding.", at + 1)
        }
        return ids
    }

    @Test
    fun `every view of the sign-in screen sits in one scroll view that fills the screen`() {
        assertEquals("FrameLayout", root.tagName)
        val scroll = children(root).single()
        assertEquals("androidx.core.widget.NestedScrollView", scroll.tagName)
        assertEquals("@+id/login_scroll", scroll.getAttribute("android:id"))
        assertEquals("true", scroll.getAttribute("android:fillViewport"))
        for (attr in listOf("android:padding", "android:paddingTop", "android:paddingBottom", "android:paddingVertical")) {
            assertEquals(attr, "", scroll.getAttribute(attr))
        }
        val content = children(scroll).single()
        assertEquals("wrap_content", content.getAttribute("android:layout_height"))
        assertEquals("@dimen/login_screen_horizontal_padding", content.getAttribute("android:paddingHorizontal"))
        assertEquals("@dimen/login_screen_vertical_padding", content.getAttribute("android:paddingVertical"))
        val ids = descendants(content).map { it.getAttribute("android:id") }.toSet()
        for (id in listOf(
            "login_fields", "input_username", "input_password", "totp_fields", "input_totp",
            "mailbox_password_fields", "input_mailbox_password", "btn_login", "text_error", "progress_bar",
            "import_row", "btn_import_settings", "btn_view_logs",
        )) {
            assertTrue(id, "@+id/$id" in ids)
        }
        // And every other view the activity uses: none may stay outside the scrolling content.
        val bound = boundIds(activity)
        assertTrue(bound.toString(), bound.size >= 13)
        for (id in bound) assertTrue("binding.$id is not in the scrolling content", "@+id/$id" in ids)
        // Below the second weighted spacer: View sync logs, then the version, closing the content.
        val tail = children(content).takeLast(3)
        assertEquals("1", tail[0].getAttribute("android:layout_weight"))
        assertEquals("@+id/btn_view_logs", tail[1].getAttribute("android:id"))
        assertEquals("@string/version_label", tail[2].getAttribute("android:text"))
    }

    @Test
    fun `the keyboard resizes the sign-in screen and only the root takes the insets`() {
        val activities = parse("src/main/AndroidManifest.xml").getElementsByTagName("activity")
        val login = (0 until activities.length).map { activities.item(it) as Element }
            .single { it.getAttribute("android:name") == ".account.LoginActivity" }
        assertEquals("adjustResize", login.getAttribute("android:windowSoftInputMode"))
        val onCreate = code(activity.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {").substringBefore("\n    }\n"))
        assertTrue(onCreate, onCreate.contains("ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->"))
        assertTrue(onCreate, onCreate.contains("v.setPadding(bars.left, bars.top, bars.right, bars.bottom)"))
        assertFalse(activity.contains("R.dimen.login_screen_"))
    }

    @Test
    fun `an error under Sign in scrolls itself into view once it is laid out`() {
        val showError = code(activity.substringAfter("private fun showError(message: String) {").substringBefore("\n    }\n"))
        assertTrue(showError, showError.contains("binding.textError.visibility = View.VISIBLE"))
        assertTrue(
            showError,
            showError.contains("error.post { error.requestRectangleOnScreen(android.graphics.Rect(0, 0, error.width, error.height), false) }")
        )
    }
}
