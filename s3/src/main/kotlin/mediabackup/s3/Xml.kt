/*
 * Reads S3's XML responses with a streaming pull parser into a flat shape:
 *
 * ```text
 *   <ListBucketResult>                       root      = "ListBucketResult"
 *     <IsTruncated>true</IsTruncated>        fields    = {IsTruncated: true, …}   (root's leaf children)
 *     <Contents><Key>a</Key>…</Contents>     records   = [{Key: a, …}, …]         (leaf children of each
 *     <Contents>…</Contents>                                                        `recordElement`)
 *   </ListBucketResult>
 * ```
 *
 * Every response we read fits this shape, so one function replaces a parser
 * per response type. `XmlPullParser` is built into Android; kxml2 provides it on
 * the JVM.
 */
package mediabackup.s3

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream

internal class XmlDoc(val root: String, val fields: Map<String, String>, val records: List<Map<String, String>>) {
    fun field(name: String): String? = fields[name]
}

internal fun parseXml(input: InputStream, recordElement: String? = null): XmlDoc {
    val parser = XmlPullParserFactory.newInstance().newPullParser()
    parser.setInput(input, "UTF-8")
    var root = ""
    val fields = HashMap<String, String>()
    val records = ArrayList<Map<String, String>>()
    var record: HashMap<String, String>? = null
    val text = StringBuilder()
    while (true) {
        when (parser.next()) {
            XmlPullParser.START_TAG -> {
                if (parser.depth == 1) root = parser.name
                if (parser.depth == 2 && parser.name == recordElement) record = HashMap()
                text.setLength(0)
            }

            XmlPullParser.TEXT -> {
                text.append(parser.text)
            }

            XmlPullParser.END_TAG -> {
                when {
                    parser.depth == 2 && parser.name == recordElement -> {
                        records += record!!
                        record = null
                    }

                    parser.depth == 2 -> {
                        fields[parser.name] = text.toString()
                    }

                    parser.depth == 3 && record != null -> {
                        record[parser.name] = text.toString()
                    }
                }
                text.setLength(0)
            }

            XmlPullParser.END_DOCUMENT -> {
                return XmlDoc(root, fields, records)
            }
        }
    }
}

internal fun xmlEscape(value: String): String =
    value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
