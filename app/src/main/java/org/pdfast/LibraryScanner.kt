package org.pdfast

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.util.Locale

/** Un documento (PDF o CBZ) encontrado al escanear una carpeta guardada. */
data class ScannedPdf(
    val uri: String,
    val name: String,
    /** URI de árbol de la carpeta raíz donde se encontró. */
    val folderUri: String,
    /** Nombre visible de la carpeta raíz (o el texto de reserva). */
    val folderName: String
)

/** Resultado de un escaneo completo de la biblioteca. */
data class ScanOutcome(
    val pdfs: List<ScannedPdf>,
    val folderNames: Map<String, String>,
    val inaccessibleFolderUris: Set<String>
)

/**
 * Escanea las carpetas de la biblioteca con DocumentsContract + ContentResolver
 * (sin AndroidX/DocumentFile), pensado para ejecutarse FUERA del hilo principal.
 *
 * - Recursión en subcarpetas hasta [MAX_DEPTH] niveles.
 * - Tope de [MAX_PDFS_PER_FOLDER] PDFs por carpeta para no colgar con carpetas
 *   enormes (tablet pequeña: el escaneo tampoco debe tardar una eternidad).
 * - Es un documento soportado si el MIME es application/pdf, si el nombre
 *   termina en .cbz (MIME de cómic, zip, o nulo/desconocido) o si el MIME es
 *   nulo/desconocido y el nombre termina en .pdf, sin distinguir mayúsculas.
 * - Tolerante a errores: una carpeta sin acceso o borrada se omite y se marca
 *   en [ScanOutcome.inaccessibleFolderUris]; nunca lanza hacia el llamante.
 */
class LibraryScanner(
    private val contentResolver: ContentResolver,
    private val fallbackFolderName: String
) {

    fun scan(treeUriStrings: List<String>): ScanOutcome {
        val pdfs = mutableListOf<ScannedPdf>()
        val folderNames = mutableMapOf<String, String>()
        val inaccessible = mutableSetOf<String>()

        for (treeUriString in treeUriStrings) {
            val trimmed = treeUriString.trim()
            if (trimmed.isEmpty()) continue
            scanFolder(trimmed, pdfs, folderNames, inaccessible)
        }

        // Carpetas: orden por nombre (sin distinguir mayúsculas); desempate por URI.
        pdfs.sortWith(compareBy(
            { it.name.lowercase(Locale.ROOT) },
            { it.uri }
        ))
        return ScanOutcome(pdfs, folderNames, inaccessible)
    }

    private fun scanFolder(
        treeUriString: String,
        outPdfs: MutableList<ScannedPdf>,
        folderNames: MutableMap<String, String>,
        inaccessible: MutableSet<String>
    ) {
        val treeUri = try {
            Uri.parse(treeUriString)
        } catch (e: Exception) {
            inaccessible.add(treeUriString)
            return
        }
        // Nombre visible de la raíz: si la consulta falla se usa la reserva,
        // pero si luego el listado de hijos también falla, la carpeta se marca.
        val folderName = queryDisplayName(treeUri) ?: fallbackFolderName
        try {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            scanDirectory(treeUri, treeDocId, depth = 0, folderName = folderName,
                folderUriString = treeUriString, outPdfs = outPdfs)
            folderNames[treeUriString] = folderName
        } catch (e: Exception) {
            // Permiso revocado, carpeta borrada, proveedor caído...: omitir.
            inaccessible.add(treeUriString)
        }
    }

    /** Devuelve cuántos PDFs se han añadido en esta carpeta (con tope). */
    private fun scanDirectory(
        treeUri: Uri,
        parentDocId: String,
        depth: Int,
        folderName: String,
        folderUriString: String,
        outPdfs: MutableList<ScannedPdf>
    ): Int {
        var added = 0
        val childrenUri =
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cursor = contentResolver.query(
            childrenUri, PROJECTION, null, null, null
        ) ?: return 0

        cursor.use {
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idIndex < 0 || nameIndex < 0 || mimeIndex < 0) return 0

            while (it.moveToNext()) {
                if (added >= MAX_PDFS_PER_FOLDER) break
                val documentId = it.getString(idIndex) ?: continue
                val displayName = it.getString(nameIndex) ?: continue
                val mimeType = it.getString(mimeIndex)

                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (depth < MAX_DEPTH) {
                        try {
                            added += scanDirectory(
                                treeUri, documentId, depth + 1,
                                folderName, folderUriString, outPdfs
                            )
                        } catch (e: Exception) {
                            // Subcarpeta ilegible: se omite y se sigue con el resto.
                        }
                    }
                } else if (isSupported(mimeType, displayName)) {
                    val documentUri = try {
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                    } catch (e: Exception) {
                        null
                    }
                    if (documentUri != null) {
                        outPdfs.add(
                            ScannedPdf(
                                uri = documentUri.toString(),
                                name = displayName,
                                folderUri = folderUriString,
                                folderName = folderName
                            )
                        )
                        added++
                    }
                }
            }
        }
        return added
    }

    private fun isSupported(mimeType: String?, name: String): Boolean {
        if (mimeType == MIME_PDF) return true
        val lowerName = name.lowercase(Locale.ROOT)
        val unknownMime = mimeType == null || mimeType == MIME_OCTET_STREAM
        if (lowerName.endsWith(".epub")) {
            return unknownMime || mimeType == MIME_EPUB
        }
        if (lowerName.endsWith(".cbz")) {
            return unknownMime || mimeType == MIME_COMIC_ZIP || mimeType == MIME_CBZ ||
                mimeType == MIME_ZIP
        }
        return unknownMime && lowerName.endsWith(".pdf")
    }

    /**
     * Nombre visible del documento raíz del árbol. Null si no se puede leer;
     * no marca la carpeta como inaccesible por sí solo (puede fallar el nombre
     * pero el listado funcionar, p. ej. proveedores lentos).
     */
    private fun queryDisplayName(treeUri: Uri): String? {
        return try {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val documentUri =
                DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val cursor = contentResolver.query(
                documentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            ) ?: return null
            cursor.use {
                if (it.moveToFirst()) {
                    val index = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (index >= 0) {
                        it.getString(index)?.trim()?.ifEmpty { null }
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** Profundidad máxima de recursión en subcarpetas (0 = raíz). */
        private const val MAX_DEPTH = 4
        private const val MAX_PDFS_PER_FOLDER = 500
        private const val MIME_PDF = "application/pdf"
        private const val MIME_OCTET_STREAM = "application/octet-stream"
        private const val MIME_COMIC_ZIP = "application/vnd.comicbook+zip"
        private const val MIME_CBZ = "application/x-cbz"
        private const val MIME_ZIP = "application/zip"
        private const val MIME_EPUB = "application/epub+zip"

        private val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
    }
}
