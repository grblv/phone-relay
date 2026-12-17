package dev.phonerelay

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Owner-facing copy stays free of protocol words, and monospace stays on identifiers. See the UI slop cleanup spec. */
class SlopGuardTest {
    // Gradle runs unit tests from the module directory.
    private val main = File("src/main")

    private val banned =
        listOf(
            "operator", "registered", "listener", "snapshot", "acknowledgement", "backoff", "publication", "capture",
            "envelope", "codepoint", "not assumed", "is assumed", "not confirmed", "not proof", "does not prove",
            "later slice", "Keystore",
        )

    // The receiver address field. Browser IDs sit in prose subtitles, so they are not monospace today.
    private val monospaceAllowed = setOf("@+id/pairing_origin")

    private fun xml(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement

    private fun Element.all(tag: String): List<Element> {
        val list = getElementsByTagName(tag)
        return (0 until list.length).map { list.item(it) as Element }
    }

    private fun resources(prefix: String): List<File> {
        val folders = File(main, "res").listFiles()!!.filter { it.name.startsWith(prefix) }
        return folders.flatMap { it.listFiles()!!.toList() }
    }

    private fun Element.monospace() = listOf("android:fontFamily", "android:typeface").any { getAttribute(it).contains("monospace") }

    @Test
    fun stringResourcesUseNoBannedWords() {
        val found = mutableListOf<String>()
        for (file in resources("values").filter { it.name == "strings.xml" }) {
            val root = xml(file)
            for (element in root.all("string") + root.all("item")) {
                // A plural's items take their name from the plural.
                val name = element.getAttribute("name").ifEmpty { (element.parentNode as Element).getAttribute("name") }
                for (word in banned) if (element.textContent.contains(word, ignoreCase = true)) found.add("$name: $word")
            }
        }
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun monospaceIsOnlyOnIdentifiers() {
        val found = mutableListOf<String>()
        for (file in resources("layout")) {
            val root = xml(file)
            for (element in listOf(root) + root.all("*")) {
                val id = element.getAttribute("android:id")
                if (element.monospace() && id !in monospaceAllowed) found.add("${file.name}: ${id.ifEmpty { element.tagName }}")
            }
        }
        for (file in resources("values")) {
            for (style in xml(file).all("style")) {
                if (style.all("item").any { it.textContent.contains("monospace") }) found.add("${file.name}: ${style.getAttribute("name")}")
            }
        }
        for (view in File(main, "java").walk().filter { it.extension == "kt" }) {
            if (view.readText().contains("monospace", ignoreCase = true)) found.add(view.name)
        }
        assertEquals(emptyList<String>(), found)
    }
}
