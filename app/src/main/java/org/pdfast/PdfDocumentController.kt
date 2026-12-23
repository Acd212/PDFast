package org.pdfast

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Controlador del documento PDF.
 *
 * Concurrencia (decisión clave): existe UN ÚNICO hilo de trabajo persistente
 * durante toda la vida del controlador, creado una sola vez al construirlo.
 * [PdfRenderer], [PdfRenderer.Page] y el PDFium nativo que hay debajo NO
 * toleran que dos hilos los usen a la vez (en la tablet con Android 6,
 * API 23, eso provocó un SIGSEGV nativo en libpdfium dentro de un render
 * cuando se cerró un documento y se abrió otro justo después).
 *
 * Por eso NUNCA se crea otro executor al abrir un documento ni se fuerza
 * su apagado entre documentos: todas las operaciones sobre el descriptor,
 * el renderer y las páginas (abrir, renderizar, cerrar) se encolan en
 * orden FIFO en ese único executor. Si un render tarda, el cierre y la
 * apertura siguientes esperan su turno en la misma cola, así nunca hay
 * dos hilos tocando PDFium a la vez. El hilo principal nunca toca esos
 * objetos: solo invalida trabajo con el contador de generación, encola
 * tareas y recibe resultados por un [Handler] del looper principal.
 *
 * - [openWithResult] es síncrono para el llamante porque la apertura es
 *   rápida: encola UNA tarea (cerrar lo anterior si lo había + abrir) en
 *   el hilo único y espera el Future con un timeout generoso. Si hay
 *   timeout o interrupción, solo se invalida la generación: la tarea,
 *   cuando le toque el turno, verá que ya no es actual y no dejará nada
 *   abierto.
 * - [close] NO espera en el hilo principal: incrementa la generación,
 *   encola el cierre en el hilo único y recicla la caché. El cierre se
 *   ejecuta justo después de cualquier render en curso, en el mismo
 *   hilo, y una apertura posterior queda encolada detrás del cierre.
 * - [destroy] es el cierre terminal para `Activity.onDestroy`: encola
 *   el cierre y apaga el executor (sin esperar en main).
 * - Los renders obsoletos se invalidan con un contador de generación: al
 *   pedir una página nueva (o al cancelar/cerrar) se incrementa, y
 *   cualquier tarea o callback de una generación anterior se descarta
 *   sin tocar la UI ni vaciar la cola del executor.
 * - Bitmaps: RGB_565 y a ancho de pantalla (nunca a resolución del PDF);
 *   en API antiguas (p. ej. API 23) `PdfRenderer.Page.render()` solo
 *   admite ARGB_8888, así que ahí se usa ese formato como fallback (ver
 *   renderBitmapOnWorker). Caché LRU dimensionada a ~1/6 (acotada a
 *   6-48 MB) del heap máximo, medida en bytes e indexada solo por índice
 *   de página.
 * - Miniaturas de portada de la biblioteca ([requestThumbnail]): la primera
 *   página de un PDF sin abrir se renderiza también en este único hilo,
 *   porque PDFium no tolera dos hilos usando PdfRenderer a la vez; nunca
 *   se crea un segundo executor solo para miniaturas.
 *
 * Gestión de bitmaps reciclados: la caché NUNCA recicla en `entryRemoved`,
 * porque el bitmap descartado puede seguir dibujándose en la vista
 * (reciclarlo provocaría "Canvas: trying to use a recycled bitmap").
 * Los bitmaps descartados quedan para el GC (en Android los píxeles
 * viven en memoria gestionada por el objeto Bitmap) y solo se reciclan
 * de forma determinista en [close] / [destroy] / al abrir otro
 * documento, cuando el llamante ya ha desvinculado el bitmap de la
 * vista (MainActivity limpia la vista antes de llamar).
 */
class PdfDocumentController(
    private val contentResolver: ContentResolver
) : PageSource {

    private val mainHandler = Handler(Looper.getMainLooper())

    // Contador de generación: invalida renders/callbacks pendientes de forma segura.
    private val generation = AtomicInteger(0)

    // Generación del documento: descarta los prefetch en vuelo al cerrar o
    // abrir otro documento, sin depender de la generación de peticiones.
    private val docGeneration = AtomicInteger(0)

    // UN ÚNICO executor de un solo hilo para toda la vida del controlador.
    // Se crea una sola vez aquí y nunca se recrea ni se apaga entre documentos.
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    // Solo se acceden desde el hilo de trabajo (nunca desde main).
    private var parcelFileDescriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    private val cache: LruCache<Int, Bitmap> = object : LruCache<Int, Bitmap>(cacheSizeBytes()) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount

        // Deliberadamente sin recycle(): el bitmap puede estar en pantalla.
        // Ver el comentario de clase sobre la gestión de bitmaps.
        override fun entryRemoved(
            evicted: Boolean,
            key: Int,
            oldValue: Bitmap,
            newValue: Bitmap?
        ) {
            // No reciclar aqui: la vista podria estar dibujando oldValue.
        }
    }

    /** Número de páginas del documento abierto (0 si no hay documento). */
    @Volatile
    override var pageCount: Int = 0
        private set

    /** True mientras hay un documento abierto correctamente. */
    @Volatile
    override var isOpen: Boolean = false
        private set

    /** Último resultado de apertura (útil para mensajes de error). */
    @Volatile
    var lastOpenResult: OpenResult = OpenResult.ERROR
        private set

    /**
     * Abre el PDF indicado. Atajo booleano sobre [openWithResult].
     * Debe llamarse desde el hilo principal y sin un documento en pantalla
     * mostrado por la vista, o limpiando antes el bitmap visible
     * (al abrir otro documento se reciclan los bitmaps de la caché anterior).
     */
    fun open(uri: Uri): Boolean = openWithResult(uri) == OpenResult.SUCCESS

    /**
     * Abre el PDF en el hilo de trabajo único y espera el resultado (con
     * timeout generoso). Antes, en esa misma tarea encolada, se cierra el
     * documento anterior si lo había (p. ej. una primera apertura sin
     * [close] previo): todo queda serializado en el mismo hilo.
     */
    override fun openWithResult(uri: Uri): OpenResult {
        // Incrementar una vez invalida renders/callbacks previos; ese valor
        // es la generación de esta apertura.
        val gen = generation.incrementAndGet()
        docGeneration.incrementAndGet()
        pageCount = 0
        isOpen = false
        // El llamante ya limpió la vista (desvinculó el bitmap visible)
        // antes de llamar: por eso aquí sí es seguro reciclar la caché.
        recycleCacheBitmaps()

        val result = try {
            // UNA sola tarea: primero cerrar lo que pudiera estar abierto
            // y luego abrir. Nunca se crea un executor nuevo por documento.
            val future = executor.submit(Callable<OpenResult> {
                closeRendererAndPfd()
                openOnWorker(uri, gen)
            })
            future.get(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            // Invalidar la apertura pendiente sin forzar el apagado del
            // executor: cuando la tarea se ejecute verá gen obsoleto.
            generation.incrementAndGet()
            OpenResult.ERROR
        } catch (e: Exception) {
            // Timeout o cualquier otro fallo (incluido un rechazo tras
            // destroy()): igual, solo invalidar la generación. La tarea
            // encolada comprobará isCurrent(gen) y no dejará nada abierto.
            generation.incrementAndGet()
            OpenResult.ERROR
        }
        lastOpenResult = result
        if (result != OpenResult.SUCCESS) {
            pageCount = 0
            isOpen = false
        }
        return result
    }

    /**
     * Pide el render de la página [index] a un ancho objetivo de [targetWidthPx].
     * - Si [index] está fuera de rango o no hay documento abierto, se ignora.
     * - Si la página está en caché con ese ancho, se entrega en el hilo principal.
     * - Si no, se encola el render en el hilo de trabajo único; al terminar
     *   se guarda en caché y se entrega por [callback] en el hilo principal
     *   solo si la generación sigue vigente.
     * - Cualquier fallo de render entrega `null` por [callback]; nunca crashea.
     *
     * Pedir una página nueva invalida automáticamente la petición anterior.
     * Los renders obsoletos encolados se descartan al empezar (isCurrent) o
     * al terminar, sin vaciar nunca la cola del executor.
     */
    override fun requestPage(index: Int, targetWidthPx: Int, callback: (Bitmap?) -> Unit) {
        if (!isOpen || index < 0 || index >= pageCount) return

        val gen = generation.incrementAndGet()
        val width = effectiveTargetWidth(targetWidthPx)

        val cached = cache.get(index)
        if (cached != null && !cached.isRecycled && cached.width == width) {
            mainHandler.post {
                if (isCurrent(gen)) callback(cached)
            }
            return
        }

        try {
            executor.execute {
                // Descarte al empezar: si la petición ya es obsoleta, ni renderizar.
                if (!isCurrent(gen) || !isOpen) return@execute
                // Un prefetch pudo dejar la página en caché mientras esta
                // petición esperaba en la cola: aprovecharla sin re-renderizar.
                val cachedOnWorker = cache.get(index)
                if (cachedOnWorker != null && !cachedOnWorker.isRecycled &&
                    cachedOnWorker.width == width
                ) {
                    mainHandler.post {
                        if (isCurrent(gen)) callback(cachedOnWorker)
                    }
                    return@execute
                }
                val bitmap = renderBitmapOnWorker(index, width)
                if (bitmap == null) {
                    mainHandler.post {
                        if (isCurrent(gen)) callback(null)
                    }
                    return@execute
                }
                if (!isCurrent(gen)) {
                    // Nadie ha visto este bitmap todavía: es seguro reciclarlo.
                    bitmap.recycle()
                    return@execute
                }
                // La caché indexa solo por índice: si el ancho cambió (rotación),
                // el bitmap anterior de este índice queda fuera de la caché sin
                // reciclar (entryRemoved no recicla por seguridad); lo libera GC.
                cache.put(index, bitmap)
                mainHandler.post {
                    if (isCurrent(gen)) callback(bitmap)
                }
            }
        } catch (e: RejectedExecutionException) {
            // Executor apagado (destroy): entregar el fallo sin crashear.
            mainHandler.post {
                if (isCurrent(gen)) callback(null)
            }
        }
    }

    /**
     * Precarga en segundo plano las páginas vecinas de [currentIndex] para que
     * el siguiente swipe no espere al render. Se encolan en el hilo único
     * (detrás de lo pendiente) y se descartan solas si el documento se cierra
     * o se abre otro (ver [docGeneration]).
     */
    override fun prefetchAdjacent(currentIndex: Int, targetWidthPx: Int) {
        if (!isOpen) return
        val width = effectiveTargetWidth(targetWidthPx)
        val docGen = docGeneration.get()
        // Primero la siguiente: es el caso más común y la cola es FIFO.
        prefetchPage(currentIndex + 1, width, docGen)
        prefetchPage(currentIndex - 1, width, docGen)
    }

    private fun prefetchPage(index: Int, width: Int, docGen: Int) {
        if (index < 0 || index >= pageCount) return
        val cached = cache.get(index)
        if (cached != null && !cached.isRecycled && cached.width == width) return
        if (executor.isShutdown) return
        try {
            executor.execute {
                // Documento cerrado o cambiado: descartar sin tocar nada.
                if (docGen != docGeneration.get() || !isOpen) return@execute
                if (index < 0 || index >= pageCount) return@execute
                val cachedOnWorker = cache.get(index)
                if (cachedOnWorker != null && !cachedOnWorker.isRecycled &&
                    cachedOnWorker.width == width
                ) {
                    return@execute
                }
                val bitmap = renderBitmapOnWorker(index, width) ?: return@execute
                if (docGen != docGeneration.get() || !isOpen) {
                    // Cerraron mientras se renderizaba: nadie lo ha visto.
                    runCatching { bitmap.recycle() }
                    return@execute
                }
                cache.put(index, bitmap)
                // Por si cerraron justo entre la comprobación y el put.
                if (docGen != docGeneration.get() || !isOpen) {
                    val removed = cache.remove(index)
                    if (removed === bitmap && !bitmap.isRecycled) {
                        runCatching { bitmap.recycle() }
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // Executor apagado justo ahora: no hay nada que precargar.
        }
    }

    /**
     * Pide la miniatura de portada (primera página) del PDF de la biblioteca
     * indicado en [uri], a un ancho objetivo de [targetWidthPx] acotado a
     * [64, 384] px. El render se encola en el MISMO executor único de un
     * hilo (PDFium no tolera dos hilos tocando PdfRenderer a la vez) y el
     * resultado se entrega siempre exactamente una vez por [callback] en el
     * hilo principal: el bitmap si todo va bien, o null si hay cualquier
     * fallo (executor apagado, documento abierto o cambiado mientras
     * tanto, PDF cifrado, error de render o memoria insuficiente).
     *
     * Durante la lectura no se piden miniaturas: si hay un documento
     * abierto al empezar la tarea, esta se descarta sin tocar nada. Un PDF
     * cifrado ni siquiera llega a construir un PdfRenderer (ver
     * [pdfLooksEncrypted]).
     */
    override fun requestThumbnail(uri: Uri, targetWidthPx: Int, callback: (Bitmap?) -> Unit) {
        val width = targetWidthPx.coerceIn(64, 384)
        if (executor.isShutdown) {
            mainHandler.post { callback(null) }
            return
        }
        val docGen = docGeneration.get()
        try {
            executor.execute {
                var bitmap: Bitmap? = null
                var page: PdfRenderer.Page? = null
                var thumbRenderer: PdfRenderer? = null
                var pfd: ParcelFileDescriptor? = null
                var success = false
                try {
                    // Durante la lectura no se piden miniaturas; y si se
                    // abrió/cerró un documento, las pendientes se descartan.
                    if (isOpen || docGen != docGeneration.get()) {
                        mainHandler.post { callback(null) }
                        return@execute
                    }
                    if (pdfLooksEncrypted(uri)) {
                        // NO construir PdfRenderer con PDF cifrado: en API 23
                        // corrompe pdfium (ver pdfLooksEncrypted).
                        mainHandler.post { callback(null) }
                        return@execute
                    }
                    val openedPfd = contentResolver.openFileDescriptor(uri, "r")
                    if (openedPfd == null) {
                        mainHandler.post { callback(null) }
                        return@execute
                    }
                    pfd = openedPfd
                    val createdRenderer = PdfRenderer(openedPfd)
                    thumbRenderer = createdRenderer
                    if (createdRenderer.pageCount <= 0) {
                        mainHandler.post { callback(null) }
                        return@execute
                    }
                    val openedPage = createdRenderer.openPage(0)
                    page = openedPage
                    if (openedPage.width <= 0 || openedPage.height <= 0) {
                        mainHandler.post { callback(null) }
                        return@execute
                    }
                    val scale = width.toFloat() / openedPage.width.toFloat()
                    val height = (openedPage.height * scale).toInt().coerceAtLeast(1)

                    var newBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
                    bitmap = newBitmap
                    newBitmap.eraseColor(Color.WHITE)

                    val matrix = Matrix()
                    matrix.setScale(scale, scale)
                    try {
                        openedPage.render(
                            newBitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                        )
                    } catch (e: IllegalArgumentException) {
                        // API 23 solo admite ARGB_8888 en Page.render():
                        // reciclar el RGB_565 y reintentar con ese formato.
                        newBitmap.recycle()
                        bitmap = null
                        newBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bitmap = newBitmap
                        newBitmap.eraseColor(Color.WHITE)
                        openedPage.render(
                            newBitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                        )
                    }

                    if (docGen != docGeneration.get() || isOpen) {
                        // Cerraron/abrieron mientras se renderizaba: nadie ha
                        // visto este bitmap, es seguro reciclarlo (el finally
                        // no lo repetirá: ya estará reciclado).
                        if (!newBitmap.isRecycled) runCatching { newBitmap.recycle() }
                        mainHandler.post { callback(null) }
                        return@execute
                    }
                    success = true
                    mainHandler.post { callback(newBitmap) }
                } catch (e: OutOfMemoryError) {
                    // El finally recicla el bitmap parcial si lo hubiera.
                    mainHandler.post { callback(null) }
                } catch (e: Exception) {
                    mainHandler.post { callback(null) }
                } finally {
                    // Si no se entregó con éxito, el bitmap a medias nunca
                    // llegó a la vista: reciclarlo es seguro.
                    if (!success) {
                        bitmap?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                    }
                    try {
                        page?.close()
                    } catch (e: Exception) {
                        // Cerrar la página no debe tumbar la miniatura.
                    }
                    try {
                        thumbRenderer?.close()
                    } catch (e: Exception) {
                        // Ignorar: estamos cerrando de todos modos.
                    }
                    try {
                        pfd?.close()
                    } catch (e: Exception) {
                        // Ignorar: estamos cerrando de todos modos.
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            mainHandler.post { callback(null) }
        }
    }

    /**
     * Invalida los renders pendientes sin cerrar el documento y sin tocar
     * la cola del executor: las tareas obsoletas se descartarán solas al
     * empezar o al terminar (ver [requestPage]).
     */
    fun cancelPending() {
        generation.incrementAndGet()
    }

    /**
     * Cierra el documento sin esperar en el hilo principal: invalida los
     * callbacks, encola el cierre del renderer/PFD en el hilo de trabajo
     * único (se ejecutará justo después de cualquier render en curso, en
     * ese mismo hilo) y recicla los bitmaps de la caché. Idempotente.
     * El llamante debe haber desvinculado antes el bitmap visible de la
     * vista; por eso el reciclado de la caché sí es seguro aquí.
     */
    override fun close() {
        generation.incrementAndGet()
        docGeneration.incrementAndGet()
        isOpen = false
        pageCount = 0
        // Sin esperar con Future.get ni apagar el executor: el cierre va
        // encolado detrás de lo que esté en curso, y una apertura
        // posterior se encolará detrás de este cierre.
        if (!executor.isShutdown) {
            executor.execute { closeRendererAndPfd() }
        }
        recycleCacheBitmaps()
    }

    /**
     * Cierre terminal para `Activity.onDestroy`: invalida lo pendiente,
     * encola el cierre del renderer/PFD en el hilo de trabajo y apaga el
     * executor sin esperar en main (la tarea de cierre encolada sí se
     * ejecutará y el hilo terminará). Después recicla la caché, asumiendo
     * que la vista ya está desvinculada. Idempotente: una segunda llamada
     * (executor ya apagado) es un no-op salvo el reciclado, ya vacío.
     */
    override fun destroy() {
        generation.incrementAndGet()
        docGeneration.incrementAndGet()
        isOpen = false
        pageCount = 0
        if (!executor.isShutdown) {
            executor.execute { closeRendererAndPfd() }
            executor.shutdown()
        }
        recycleCacheBitmaps()
    }

    // ------------------------------------------------------------------
    // Parte ejecutada en el hilo de trabajo (único hilo que toca PdfRenderer)
    // ------------------------------------------------------------------

    private fun openOnWorker(uri: Uri, gen: Int): OpenResult {
        // Si la petición ya quedó obsoleta (p. ej. timeout en main), ni abrir.
        if (!isCurrent(gen)) return OpenResult.ERROR

        var pfd: ParcelFileDescriptor? = null
        var newRenderer: PdfRenderer? = null
        return try {
            val openedPfd = contentResolver.openFileDescriptor(uri, "r")
            if (openedPfd == null) {
                pageCount = 0
                isOpen = false
                OpenResult.ERROR
            } else {
                pfd = openedPfd
                if (pdfLooksEncrypted(uri)) {
                    // NO crear PdfRenderer: en API 23 su fallo por contraseña
                    // deja pdfium global corrupto y el siguiente PDF del
                    // proceso crashea (SIGSEGV nativo). Ver pdfLooksEncrypted.
                    closeQuietly(null, openedPfd)
                    pfd = null
                    pageCount = 0
                    isOpen = false
                    OpenResult.PASSWORD_PROTECTED
                } else {
                    // PdfRenderer también lanza SecurityException si el PDF
                    // tiene contraseña (respaldo si la heurística no lo pilló).
                    val createdRenderer = PdfRenderer(openedPfd)
                    newRenderer = createdRenderer
                    if (!isCurrent(gen)) {
                        // Ya no es actual: cerrar lo recién abierto y no publicar nada.
                        closeQuietly(createdRenderer, openedPfd)
                        pageCount = 0
                        isOpen = false
                        OpenResult.ERROR
                    } else {
                        // Publicar éxito: los campos solo se asignan desde aquí.
                        parcelFileDescriptor = openedPfd
                        renderer = createdRenderer
                        pageCount = createdRenderer.pageCount
                        isOpen = true
                        OpenResult.SUCCESS
                    }
                }
            }
        } catch (e: SecurityException) {
            closeQuietly(newRenderer, pfd)
            pageCount = 0
            isOpen = false
            OpenResult.PASSWORD_PROTECTED
        } catch (e: Exception) {
            closeQuietly(newRenderer, pfd)
            pageCount = 0
            isOpen = false
            OpenResult.ERROR
        }
    }

    /**
     * Heurística de PDF cifrado: busca en el archivo una entrada de trailer
     * `/Encrypt` seguida de referencia indirecta (`N 0 R`) o de diccionario
     * directo (`<<`). Se lee por bloques con un pequeño solape para no perder
     * un patrón partido entre dos lecturas.
     *
     * Motivo (API 23): construir PdfRenderer con un PDF protegido lanza
     * SecurityException, pero además deja pdfium en un estado global corrupto
     * (comprobado en la tablet FUN_TAB: tras abrir un PDF protegido, abrir
     * cualquier otro PDF provoca SIGSEGV nativo en libpdfium). Por eso se
     * detecta antes de crear el PdfRenderer y no se toca pdfium.
     * Cualquier fallo de lectura devuelve false: se sigue el camino normal.
     */
    private fun pdfLooksEncrypted(uri: Uri): Boolean {
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                var carry = ""
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    val chunk = carry + String(buffer, 0, read, Charsets.ISO_8859_1)
                    if (ENCRYPT_PATTERN.containsMatchIn(chunk)) return true
                    carry = if (chunk.length > ENCRYPT_OVERLAP_CHARS) {
                        chunk.substring(chunk.length - ENCRYPT_OVERLAP_CHARS)
                    } else {
                        chunk
                    }
                }
                false
            } ?: false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Renderiza la página [index] a [targetWidthPx] de ancho en el hilo de
     * trabajo. Solo abre, renderiza y cierra la página: NO comprueba
     * generación ni toca la caché (eso lo decide quien llama). Devuelve null
     * si el render falla.
     */
    private fun renderBitmapOnWorker(index: Int, targetWidthPx: Int): Bitmap? {
        val currentRenderer = renderer ?: return null
        var page: PdfRenderer.Page? = null
        var bitmap: Bitmap? = null
        var success = false
        return try {
            page = currentRenderer.openPage(index)
            if (page.width <= 0 || page.height <= 0) return null

            val scale = targetWidthPx.toFloat() / page.width.toFloat()
            val width = targetWidthPx
            val height = (page.height * scale).toInt().coerceAtLeast(1)

            var newBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
            bitmap = newBitmap
            newBitmap.eraseColor(Color.WHITE)

            val matrix = Matrix()
            matrix.setScale(scale, scale)
            try {
                page.render(newBitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            } catch (e: IllegalArgumentException) {
                // API antiguas (p. ej. API 23) solo admiten ARGB_8888 en
                // PdfRenderer.Page.render(): reintentar con ese formato.
                newBitmap.recycle()
                bitmap = null
                newBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap = newBitmap
                newBitmap.eraseColor(Color.WHITE)
                page.render(newBitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }

            success = true
            newBitmap
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        } finally {
            // Si el render falló, el bitmap a medias nunca llegó a la vista:
            // reciclarlo es seguro. Si se devolvió con éxito, no tocarlo.
            if (!success) {
                bitmap?.let { if (!it.isRecycled) runCatching { it.recycle() } }
            }
            try {
                page?.close()
            } catch (e: Exception) {
                // Cerrar la página no debe tumbar el render.
            }
        }
    }

    /**
     * Cierra renderer y PFD ya publicados. Idempotente.
     * Solo debe invocarse desde tareas del executor (hilo de trabajo).
     */
    private fun closeRendererAndPfd() {
        try {
            renderer?.close()
        } catch (e: Exception) {
            // Ignorar: estamos cerrando de todos modos.
        }
        renderer = null
        try {
            parcelFileDescriptor?.close()
        } catch (e: Exception) {
            // Ignorar: estamos cerrando de todos modos.
        }
        parcelFileDescriptor = null
    }

    /**
     * Cierra un renderer/PFD todavía no publicados en los campos (apertura
     * fallida o ya obsoleta). Solo debe invocarse desde el hilo de trabajo.
     * Si algún campo apuntara a esos objetos, lo anula para no dejar
     * referencias a objetos ya cerrados.
     */
    private fun closeQuietly(rendererToClose: PdfRenderer?, pfdToClose: ParcelFileDescriptor?) {
        try {
            rendererToClose?.close()
        } catch (e: Exception) {
            // Ignorar: estamos cerrando de todos modos.
        }
        if (renderer === rendererToClose) {
            renderer = null
        }
        try {
            pfdToClose?.close()
        } catch (e: Exception) {
            // Ignorar: estamos cerrando de todos modos.
        }
        if (parcelFileDescriptor === pfdToClose) {
            parcelFileDescriptor = null
        }
    }

    // ------------------------------------------------------------------
    // Coordinación con el hilo principal
    // ------------------------------------------------------------------

    private fun isCurrent(gen: Int): Boolean = gen == generation.get()

    /** Recicla todos los bitmaps de la caché. El llamante ya limpió la vista. */
    private fun recycleCacheBitmaps() {
        // Vaciar ANTES de reciclar: LruCache recalcula sizeOf al vaciarse y un
        // bitmap ya reciclado puede reportar otro tamaño, lo que lanza
        // IllegalStateException ("sizeOf() is reporting inconsistent
        // results") en Android 14.
        val snapshot = cache.snapshot()
        cache.evictAll()
        for (bitmap in snapshot.values) {
            if (!bitmap.isRecycled) {
                try {
                    bitmap.recycle()
                } catch (e: Exception) {
                    // Ya reciclado o en uso indebido: el GC terminará de liberar.
                }
            }
        }
    }

    /** Ancho efectivo de render: objetivo acotado para no crear bitmaps enormes. */
    private fun effectiveTargetWidth(targetWidthPx: Int): Int {
        if (targetWidthPx <= 0) return DEFAULT_TARGET_WIDTH_PX
        return targetWidthPx.coerceAtMost(MAX_TARGET_WIDTH_PX)
    }

    private fun cacheSizeBytes(): Int {
        // Hasta ~3 páginas A4 a 1024 px en ARGB_8888 (~6 MB cada una):
        // 1/6 del heap máximo, acotado a [6 MB, 48 MB].
        val sixth = Runtime.getRuntime().maxMemory() / 6
        val min = (6 * 1024 * 1024).toLong()
        val max = (48 * 1024 * 1024).toLong()
        return sixth.coerceIn(min, max).toInt()
    }

    companion object {
        private const val MAX_TARGET_WIDTH_PX = 2048
        private const val DEFAULT_TARGET_WIDTH_PX = 1024
        private const val OPEN_TIMEOUT_SECONDS = 20L

        // /Encrypt como referencia indirecta de trailer (N 0 R) o diccionario.
        private val ENCRYPT_PATTERN = Regex("/Encrypt\\s+(\\d+\\s+\\d+\\s+R|<<)")

        // Solape entre bloques de lectura para no perder un patrón partido.
        private const val ENCRYPT_OVERLAP_CHARS = 64
    }
}
