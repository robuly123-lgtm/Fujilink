package studio.fujilink

import org.w3c.dom.Element
import studio.fujilink.core.AppText
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** Supplies the Android resource tables to JVM tests without an Android runtime. */
internal object TestText {
    private val ids: Map<Int, String> by lazy {
        R.string::class.java.fields
            .filter { it.type == Int::class.javaPrimitiveType }
            .associate { it.getInt(null) to it.name }
    }

    @Synchronized fun install(english: Boolean = false) {
        val directory = if (english) "values-en" else "values"
        val project = generateSequence(File("").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "src/main/res/$directory"), File(it, "app/src/main/res/$directory")) }
            .firstOrNull { it.isDirectory }
            ?: error("Localization source resource directory not found")
        val factory = DocumentBuilderFactory.newInstance().apply { isExpandEntityReferences = false }
        val strings = mutableMapOf<String, String>()
        project.listFiles { file -> file.extension == "xml" }?.forEach { file ->
            val xml = factory.newDocumentBuilder().parse(file)
            val nodes = xml.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val node = nodes.item(i) as Element
                val raw = node.textContent
                strings[node.getAttribute("name")] = raw
                    .replace("\\n", "\n").replace("\\'", "'")
                    .replace("\\\"", "\"").replace("\\\\", "\\")
            }
        }
        val byId = ids.entries.associate { (id, name) -> id to (strings[name] ?: error("Missing string resource $name")) }
        AppText.installResolverForTests { id, args ->
            val pattern = byId[id] ?: error("Unknown string resource id $id")
            if (args.isEmpty()) pattern else String.format(Locale.ROOT, pattern, *args)
        }
    }
}
