package org.pdfast

import android.graphics.Bitmap
import android.net.Uri

/** Resultado de abrir un documento. */
enum class OpenResult {
    SUCCESS,

    /** El documento está cifrado con contraseña (solo PDF). */
    PASSWORD_PROTECTED,

    ERROR
}

/**
 * Fuente paginada de un documento (PDF o cómic CBZ): apertura, render
 * asíncrono de páginas y miniaturas, precarga de vecinas y cierre.
 *
 * Cada implementación es dueña de UN hilo de trabajo persistente y de su
 * caché de bitmaps; los callbacks llegan siempre en el hilo principal y
 * como mucho una vez por petición (bitmap o null).
 */
interface PageSource {

    /** Número de páginas del documento abierto (0 si no hay ninguno). */
    val pageCount: Int

    /** True mientras hay un documento abierto correctamente. */
    val isOpen: Boolean

    fun openWithResult(uri: Uri): OpenResult

    fun requestPage(index: Int, targetWidthPx: Int, callback: (Bitmap?) -> Unit)

    fun prefetchAdjacent(index: Int, targetWidthPx: Int)

    fun requestThumbnail(uri: Uri, targetWidthPx: Int, callback: (Bitmap?) -> Unit)

    fun close()

    fun destroy()
}
