package org.pdfast

import android.content.Context
import android.net.Uri
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Un capítulo del spine de un EPUB, resuelto a una ruta dentro de la caché. */
data class EpubChapter(val title: String, val href: String)

/** EPUB abierto: capítulos en orden de lectura y carpeta extraída en caché. */
data class EpubBook(val title: String, val chapters: List<EpubChapter>, val baseDir: File)

/**
 * Lector mínimo de EPUB (solo EPUB sin DRM) con el framework:
 * descomprime el ZIP en la caché interna, localiza el OPF por
 * META-INF/container.xml y de ahí saca el título, el spine (orden de
 * lectura) y los títulos de capítulo del índice NCX. El contenido se
 * muestra después en un WebView; aquí no se renderiza nada.
 *
 * Sin dependencias externas y sin permisos: se lee por el stream que da
 * SAF. La extracción está acotada en tamaño y valida rutas (anti zip-slip).
 */
object EpubDocument {

    /**
     * Abre [uri] y deja el libro extraído en caché, o null si no es un
     * EPUB legible. El llamante debe borrar el libro con [close] al salir.
     */
    fun open(context: Context, uri: Uri): EpubBook? {
        val baseDir = File(context.cacheDir, "epub/${uri.toString().hashCode().toString(16)}")
        deleteRecursively(baseDir)
        if (!baseDir.mkdirs()) return null
        return try {
            if (!extract(context, uri, baseDir)) {
                deleteRecursively(baseDir)
                return null
            }
            val book = parse(baseDir)
            if (book == null || book.chapters.isEmpty()) {
                deleteRecursively(baseDir)
                null
            } else {
                book
            }
        } catch (e: Exception) {
            deleteRecursively(baseDir)
            null
        }
    }

    /** Borra la carpeta extraída del libro. */
    fun close(book: EpubBook?) {
        if (book != null) deleteRecursively(book.baseDir)
    }

    // ------------------------------------------------------------------
    // Extracción y parseo
    // ------------------------------------------------------------------

    private fun extract(context: Context, uri: Uri, baseDir: File): Boolean {
        val input = context.contentResolver.openInputStream(uri) ?: return false
        var total = 0L
        input.use { stream ->
            ZipInputStream(stream).use { zip ->
                val root = baseDir.canonicalFile
                var entry = zip.nextEntry
                while (entry != null) {
                    val target = File(baseDir, entry.name).canonicalFile
                    val inside = target.path.startsWith(root.path + File.separator)
                    if (inside) {
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            target.outputStream().use { out ->
                                val buffer = ByteArray(32 * 1024)
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read < 0) break
                                    total += read
                                    if (total > MAX_EXTRACT_BYTES) return false
                                    out.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                    entry = zip.nextEntry
                }
            }
        }
        return true
    }

    private fun parse(baseDir: File): EpubBook? {
        val containerFile = File(baseDir, "META-INF/container.xml")
        if (!containerFile.isFile) return null

        var opfPath: String? = null
        containerFile.inputStream().use { input ->
            val parser = newParser(input)
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG &&
                    localName(parser.name) == "rootfile"
                ) {
                    opfPath = parser.getAttributeValue(null, "full-path")
                    if (opfPath != null) break
                }
            }
        }
        val opfFile = opfPath?.let {
            File(baseDir, Uri.decode(it)).canonicalFile
        } ?: return null
        if (!opfFile.isFile) return null
        val opfDir = opfFile.parentFile ?: baseDir

        var title = ""
        val manifest = mutableMapOf<String, String>()
        val spineIds = mutableListOf<String>()
        var ncxHref: String? = null
        opfFile.inputStream().use { input ->
            val parser = newParser(input)
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                when (localName(parser.name)) {
                    "title" -> if (title.isEmpty()) title = parser.nextText().trim()
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id")
                        val href = parser.getAttributeValue(null, "href")
                        if (id != null && href != null) {
                            manifest[id] = href
                            if (parser.getAttributeValue(null, "media-type") ==
                                "application/x-dtbncx+xml"
                            ) {
                                ncxHref = href
                            }
                        }
                    }
                    "itemref" -> {
                        parser.getAttributeValue(null, "idref")?.let { spineIds.add(it) }
                    }
                }
            }
        }

        // Títulos del índice NCX: ruta canónica del capítulo -> etiqueta.
        val labels = mutableMapOf<String, String>()
        if (ncxHref != null) {
            val ncxFile = File(opfDir, Uri.decode(ncxHref)).canonicalFile
            if (ncxFile.isFile) {
                var navLabel: String? = null
                ncxFile.inputStream().use { input ->
                    val parser = newParser(input)
                    while (parser.next() != XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType != XmlPullParser.START_TAG) continue
                        when (localName(parser.name)) {
                            "text" -> navLabel = parser.nextText().trim()
                            "content" -> {
                                val src = parser.getAttributeValue(null, "src")
                                val label = navLabel
                                if (src != null && label != null) {
                                    val path = File(
                                        opfDir,
                                        Uri.decode(src.substringBefore('#'))
                                    ).canonicalPath
                                    // putIfAbsent es un método por defecto de
                                    // Java 8 que no existe en API 23.
                                    if (!labels.containsKey(path)) {
                                        labels[path] = label
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val root = baseDir.canonicalFile
        val chapters = spineIds.mapIndexedNotNull { index, idref ->
            val href = manifest[idref] ?: return@mapIndexedNotNull null
            val file = File(opfDir, Uri.decode(href)).canonicalFile
            if (!file.isFile || !file.path.startsWith(root.path + File.separator)) {
                return@mapIndexedNotNull null
            }
            EpubChapter(
                title = labels[file.canonicalPath] ?: "Capítulo ${index + 1}",
                href = file.relativeTo(root).path
            )
        }
        return EpubBook(
            title = title.ifEmpty { opfFile.nameWithoutExtension },
            chapters = chapters,
            baseDir = baseDir
        )
    }

    private fun newParser(input: InputStream): XmlPullParser {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)
        return parser
    }

    private fun localName(name: String?): String = name?.substringAfter(':') ?: ""

    private fun deleteRecursively(file: File) {
        try {
            if (file.isDirectory) {
                file.listFiles()?.forEach { deleteRecursively(it) }
            }
            file.delete()
        } catch (e: Exception) {
            // Sin permiso o ya borrado: la caché la limpia el sistema.
        }
    }

    // Tope de descompresión: evita llenar la caché con un ZIP "bomba".
    private const val MAX_EXTRACT_BYTES = 300L * 1024 * 1024
}
