package io.github.cia3ds.desktop

import io.github.cia3ds.ResourceNames
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

object DesktopResources {
    private val document = open("/values/strings.xml").use {
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement
    }
    private val strings: Map<String, String> = elements(document, "string")
        .associate { it.getAttribute("name") to unescape(it.textContent) }
    private val plurals: Map<String, Map<String, String>> = elements(document, "plurals")
        .associate { group ->
            group.getAttribute("name") to elements(group, "item")
                .associate { it.getAttribute("quantity") to unescape(it.textContent) }
        }

    fun string(id: Int): String =
        if (id == android.R.string.ok) "OK" else strings.getValue(ResourceNames.string[id])

    fun string(id: Int, vararg args: Any?): String =
        String.format(Locale.getDefault(), string(id), *args)

    fun plural(id: Int, count: Int, vararg args: Any?): String {
        val forms = plurals.getValue(ResourceNames.plurals[id])
        val text = forms[if (count == 1) "one" else "other"] ?: forms.getValue("other")
        return if (args.isEmpty()) text else String.format(Locale.getDefault(), text, *args)
    }

    fun drawableFile(id: Int): String = ResourceNames.drawable[id]

    fun drawableBytes(name: String): ByteArray = open("/drawable/$name").use { it.readBytes() }

    private fun open(path: String) =
        checkNotNull(DesktopResources::class.java.getResourceAsStream(path)) { path }

    private fun elements(parent: Element, tag: String): List<Element> {
        val nodes = parent.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun unescape(raw: String): String {
        val out = StringBuilder()
        val text = raw.trim()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            when {
                c == '\\' && i < text.length -> when (val next = text[i++]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'u' -> {
                        out.append(text.substring(i, i + 4).toInt(16).toChar())
                        i += 4
                    }
                    else -> out.append(next)
                }
                c == '"' -> quoted = !quoted
                !quoted && c.isWhitespace() -> {
                    while (i < text.length && text[i].isWhitespace()) i++
                    out.append(' ')
                }
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}
