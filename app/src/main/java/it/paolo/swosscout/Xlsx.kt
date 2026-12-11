package it.paolo.swosscout

import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

class XlsxResult(val players: List<Player>, val version: String?)

/**
 * Lettore minimo di file Excel (.xlsx) senza librerie esterne.
 * Legge il foglio "players" (o il primo foglio con un'intestazione valida) e,
 * se presente, la versione dei dati scritta nel foglio "menu".
 */
object XlsxReader {

    fun read(file: File): XlsxResult {
        ZipFile(file).use { zip ->
            val sheets = listSheets(zip)
            val shared = readSharedStrings(zip)

            var version: String? = null
            val menu = sheets.firstOrNull { it.first.equals("menu", ignoreCase = true) }
            if (menu != null) version = scanVersion(zip, menu.second, shared)

            val ordered = sheets.sortedBy { if (it.first.equals("players", ignoreCase = true)) 0 else 1 }
            for ((name, path) in ordered) {
                if (name.equals("menu", ignoreCase = true)) continue
                val builder = PlayerTableBuilder()
                parseSheet(zip, path, shared) { cells -> builder.accept(cells) }
                if (builder.players.isNotEmpty()) return XlsxResult(builder.players, version)
            }
            return XlsxResult(emptyList(), version)
        }
    }

    private fun newParser() = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()

    /** Elenco (nome foglio, percorso nello zip). */
    private fun listSheets(zip: ZipFile): List<Pair<String, String>> {
        val wbEntry = zip.getEntry("xl/workbook.xml") ?: return emptyList()
        val relEntry = zip.getEntry("xl/_rels/workbook.xml.rels")

        val rels = HashMap<String, String>()
        if (relEntry != null) {
            zip.getInputStream(relEntry).use { ins ->
                newParser().parse(ins, object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, atts: Attributes?) {
                        if (localName == "Relationship" && atts != null) {
                            val id = atts.getValue("Id")
                            val target = atts.getValue("Target")
                            if (id != null && target != null) rels[id] = target
                        }
                    }
                })
            }
        }

        val result = ArrayList<Pair<String, String>>()
        zip.getInputStream(wbEntry).use { ins ->
            newParser().parse(ins, object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, atts: Attributes?) {
                    if (localName == "sheet" && atts != null) {
                        val name = atts.getValue("name") ?: return
                        var rid: String? = null
                        for (i in 0 until atts.length) {
                            val ln = atts.getLocalName(i)
                            val qn = atts.getQName(i)
                            if (ln == "id" || qn == "id" || qn.endsWith(":id")) rid = atts.getValue(i)
                        }
                        val target = rid?.let { rels[it] } ?: return
                        val path = if (target.startsWith("/")) target.substring(1) else "xl/$target"
                        result.add(Pair(name, path))
                    }
                }
            })
        }
        return result
    }

    private fun readSharedStrings(zip: ZipFile): List<String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val handler = SharedStringsHandler()
        zip.getInputStream(entry).use { ins -> newParser().parse(ins, handler) }
        return handler.list
    }

    private fun parseSheet(zip: ZipFile, path: String, shared: List<String>, onRow: (List<String>) -> Unit) {
        val entry = zip.getEntry(path) ?: return
        zip.getInputStream(entry).use { ins -> newParser().parse(ins, SheetHandler(shared, onRow)) }
    }

    private fun scanVersion(zip: ZipFile, path: String, shared: List<String>): String? {
        var found: String? = null
        val regex = Regex("data version\\s+(\\S+)", RegexOption.IGNORE_CASE)
        parseSheet(zip, path, shared) { cells ->
            for (c in cells) {
                val m = regex.find(c)
                if (m != null && found == null) found = m.groupValues[1]
            }
        }
        return found
    }
}

private class SharedStringsHandler : DefaultHandler() {
    val list = ArrayList<String>(80000)
    private val sb = StringBuilder()
    private var inT = false
    private var inPhonetic = false

    override fun startElement(uri: String?, localName: String?, qName: String?, atts: Attributes?) {
        when (localName) {
            "si" -> sb.setLength(0)
            "rPh" -> inPhonetic = true
            "t" -> inT = true
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (inT && !inPhonetic) sb.append(ch, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        when (localName) {
            "t" -> inT = false
            "rPh" -> inPhonetic = false
            "si" -> list.add(sb.toString())
        }
    }
}

private class SheetHandler(
    private val shared: List<String>,
    private val onRow: (List<String>) -> Unit
) : DefaultHandler() {
    private val cells = ArrayList<String>()
    private var colIdx = 0
    private var type: String? = null
    private val text = StringBuilder()
    private var collecting = false

    private fun columnIndex(ref: String): Int {
        var n = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') n = n * 26 + (ch - 'A' + 1)
            else if (ch in 'a'..'z') n = n * 26 + (ch - 'a' + 1)
            else break
        }
        return n - 1
    }

    override fun startElement(uri: String?, localName: String?, qName: String?, atts: Attributes?) {
        when (localName) {
            "row" -> cells.clear()
            "c" -> {
                val ref = atts?.getValue("r")
                colIdx = if (ref != null) columnIndex(ref) else cells.size
                type = atts?.getValue("t")
                text.setLength(0)
            }
            "v", "t" -> collecting = true
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (collecting) text.append(ch, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        when (localName) {
            "v", "t" -> collecting = false
            "c" -> {
                val raw = text.toString()
                val value = if (type == "s") {
                    raw.trim().toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                } else {
                    raw
                }
                while (cells.size < colIdx) cells.add("")
                if (cells.size == colIdx) cells.add(value) else if (colIdx >= 0) cells[colIdx] = value
            }
            "row" -> onRow(cells)
        }
    }
}
