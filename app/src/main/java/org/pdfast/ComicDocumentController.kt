package org.pdfast

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Controlador de cómics CBZ (ZIP de imágenes).
 *
 * Misma política de concurrencia que [PdfDocumentController]: UN ÚNICO hilo
 * de trabajo persistente creado al construir el controlador, donde se
 * abren, decodifican y cierran las imágenes y donde se reciclan los
 * bitmaps de la caché. El hilo principal solo encola tareas y recibe
 * resultados por un Handler.
 *
 * - El CBZ se copia a la caché interna de la app para poder acceder a sus
 *   entradas en orden aleatorio con [ZipFile] (SAF solo da un stream). La
 *   copia se borra al cerrar el documento.
 * - Las entradas de imagen se ordenan con comparación natural, para que
 *   "p2.jpg" vaya antes que "p10.jpg".
 * - Igual que en el PDF, la caché LRU no recicla en `entryRemoved` (el
 *   bitmap puede estar en pantalla); solo se recicla en close/destroy,
 *   cuando el llamante ya desvinculó el bitmap visible.
 * - Las miniaturas de la biblioteca leen solo la primera imagen del ZIP
 *   (sin copiar el archivo entero) en este mismo hilo.
 */
class ComicDocumentController(context: Context) : PageSource {

    private val contentResolver: ContentResolver = context.applicationContext.contentResolver
    private val cacheDir = File(context.applicationContext.cacheDir, "comic").apply { mkdirs() }

    private val mainHandler = Handler(Looper.getMainLooper())

    // Invalida renders/callbacks pendientes; docGeneration descarta además
    // la precarga al cerrar o abrir otro documento.
    private val generation = AtomicInteger(0)
    private val docGeneration = AtomicInteger(0)

    // UN ÚNICO executor de un solo hilo para toda la vida del controlador.
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    // Solo se acceden desde el hilo de trabajo.
    private var zipFile: ZipFile? = null
    private var entryNames: List<String> = emptyList()
    private var cachedFile: File? = null

    private val cache: LruCache<Int, Bitmap> = object : LruCache<Int, Bitmap>(cacheSizeBytes()) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount

        // Deliberadamente sin recycle(): el bitmap puede estar en pantalla.
        override fun entryRemoved(
            evicted: Boolean,
            key: Int,
            oldValue: Bitmap,
            newValue: Bitmap?
        ) {
            // No reciclar aquí: la vista podría estar dibujando oldValue.
        }
    }

    // Ancho objetivo con el que se renderizó cada bitmap en caché: si se hace
    // zoom en modo continuo y el guardado se queda corto, hay que re-renderizar
    // (la clave de la caché es solo el índice de página).
    private val cacheTargets = ConcurrentHashMap<Int, Int>()

    /**
     * Bitmap en caché utilizable para [targetWidthPx]: se reutiliza si se
     * renderizó para un ancho igual o mayor (con margen del 25 %); si se pidió
     * más resolución (zoom hacia dentro) se devuelve null para re-renderizar.
     */
    private fun cachedPageFor(index: Int, targetWidthPx: Int): Bitmap? {
        val cached = cache.get(index) ?: return null
        if (cached.isRecycled) return null
        val renderedFor = cacheTargets[index] ?: 0
        return if (renderedFor >= (targetWidthPx * 0.75f).toInt().coerceAtLeast(1)) {
            cached
        } else {
            null
        }
    }

    @Volatile
    override var pageCount: Int = 0
        private set

    @Volatile
    override var isOpen: Boolean = false
        private set

    /**
     * Abre el CBZ: copia a caché, indexa las imágenes y ordena. Bloquea al
     * llamante hasta [OPEN_TIMEOUT_SECONDS] como máximo (la copia puede
     * tardar con cómics grandes); nunca lanza.
     */
    override fun openWithResult(uri: Uri): OpenResult {
        val gen = generation.incrementAndGet()
        docGeneration.incrementAndGet()
        pageCount = 0
        isOpen = false
        recycleCacheBitmaps()

        val result = try {
            val future = executor.submit(Callable {
                closeArchive()
                openOnWorker(uri, gen)
            })
            future.get(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            generation.incrementAndGet()
            OpenResult.ERROR
        } catch (e: Exception) {
            // Timeout, rechazo tras destroy() u otro fallo: invalidar.
            generation.incrementAndGet()
            OpenResult.ERROR
        }
        if (result != OpenResult.SUCCESS) {
            pageCount = 0
            isOpen = false
        }
        return result
    }

    private fun openOnWorker(uri: Uri, gen: Int): OpenResult {
        if (!isCurrent(gen)) return OpenResult.ERROR
        return try {
            val input = contentResolver.openInputStream(uri) ?: return OpenResult.ERROR
            val local = File(cacheDir, "doc_${uri.toString().hashCode().toString(16)}.cbz")
            input.use { ins ->
                FileOutputStream(local).use { out -> ins.copyTo(out, COPY_BUFFER_BYTES) }
            }
            cachedFile = local
            val zip = ZipFile(local)
            zipFile = zip
            val names = zip.entries().toList()
                .map { it.name }
                .filter { isImageName(it) }
                .sortedWith { a, b -> naturalCompare(a, b) }
            entryNames = names
            if (!isCurrent(gen) || names.isEmpty()) {
                closeArchive()
                pageCount = 0
                isOpen = false
                OpenResult.ERROR
            } else {
                pageCount = names.size
                isOpen = true
                OpenResult.SUCCESS
            }
        } catch (e: Exception) {
            closeArchive()
            pageCount = 0
            isOpen = false
            OpenResult.ERROR
        }
    }

    override fun requestPage(index: Int, targetWidthPx: Int, callback: (Bitmap?) -> Unit) {
        if (!isOpen || index < 0 || index >= pageCount) return

        val gen = generation.incrementAndGet()
        val width = targetWidthPx.coerceIn(MIN_TARGET_WIDTH_PX, MAX_TARGET_WIDTH_PX)

        val cached = cachedPageFor(index, width)
        if (cached != null) {
            mainHandler.post {
                if (isCurrent(gen)) callback(cached)
            }
            return
        }

        try {
            executor.execute {
                if (!isCurrent(gen) || !isOpen) return@execute
                val cachedOnWorker = cachedPageFor(index, width)
                if (cachedOnWorker != null) {
                    mainHandler.post {
                        if (isCurrent(gen)) callback(cachedOnWorker)
                    }
                    return@execute
                }
                val bitmap = renderImageOnWorker(index, width)
                if (bitmap == null) {
                    mainHandler.post {
                        if (isCurrent(gen)) callback(null)
                    }
                    return@execute
                }
                if (!isCurrent(gen)) {
                    // Nadie lo ha visto: reciclarlo es seguro.
                    runCatching { bitmap.recycle() }
                    return@execute
                }
                cache.put(index, bitmap)
                cacheTargets[index] = width
                mainHandler.post {
                    if (isCurrent(gen)) callback(bitmap)
                }
            }
        } catch (e: RejectedExecutionException) {
            mainHandler.post {
                if (isCurrent(gen)) callback(null)
            }
        }
    }

    override fun prefetchAdjacent(currentIndex: Int, targetWidthPx: Int) {
        if (!isOpen) return
        val width = targetWidthPx.coerceIn(MIN_TARGET_WIDTH_PX, MAX_TARGET_WIDTH_PX)
        val docGen = docGeneration.get()
        prefetchPage(currentIndex + 1, width, docGen)
        prefetchPage(currentIndex - 1, width, docGen)
    }

    private fun prefetchPage(index: Int, width: Int, docGen: Int) {
        if (index < 0 || index >= pageCount) return
        val cached = cachedPageFor(index, width)
        if (cached != null) return
        if (executor.isShutdown) return
        try {
            executor.execute {
                if (docGen != docGeneration.get() || !isOpen) return@execute
                if (index < 0 || index >= pageCount) return@execute
                val cachedOnWorker = cachedPageFor(index, width)
                if (cachedOnWorker != null) return@execute
                val bitmap = renderImageOnWorker(index, width) ?: return@execute
                if (docGen != docGeneration.get() || !isOpen) {
                    runCatching { bitmap.recycle() }
                    return@execute
                }
                cache.put(index, bitmap)
                cacheTargets[index] = width
                if (docGen != docGeneration.get() || !isOpen) {
                    val removed = cache.remove(index)
                    if (removed === bitmap && !bitmap.isRecycled) {
                        runCatching { bitmap.recycle() }
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // Executor apagado: no hay nada que precargar.
        }
    }

    /**
     * Miniatura de portada: lee la primera imagen del ZIP directamente del
     * stream (sin copiar el archivo entero) en el hilo único y entrega el
     * bitmap (o null) en el hilo principal.
     */
    override fun requestThumbnail(uri: Uri, targetWidthPx: Int, callback: (Bitmap?) -> Unit) {
        val width = targetWidthPx.coerceIn(MIN_THUMB_WIDTH_PX, MAX_THUMB_WIDTH_PX)
        if (executor.isShutdown) {
            mainHandler.post { callback(null) }
            return
        }
        try {
            executor.execute {
                var bitmap: Bitmap? = null
                try {
                    val bytes = firstImageBytes(uri)
                    if (bytes != null && bytes.isNotEmpty()) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth > 0) {
                            val sample = sampleSizeFor(bounds.outWidth, width)
                            val options = BitmapFactory.Options().apply {
                                inSampleSize = sample
                                inPreferredConfig = Bitmap.Config.RGB_565
                            }
                            bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                            if (bitmap == null) {
                                val argb = BitmapFactory.Options().apply {
                                    inSampleSize = sample
                                    inPreferredConfig = Bitmap.Config.ARGB_8888
                                }
                                bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, argb)
                            }
                        }
                    }
                } catch (e: OutOfMemoryError) {
                    bitmap = null
                } catch (e: Exception) {
                    bitmap = null
                }
                val result = bitmap
                mainHandler.post { callback(result) }
            }
        } catch (e: RejectedExecutionException) {
            mainHandler.post { callback(null) }
        }
    }

    /** Primer entrada de imagen del ZIP, como mucho [MAX_THUMB_ENTRY_BYTES]. */
    private fun firstImageBytes(uri: Uri): ByteArray? {
        val input = contentResolver.openInputStream(uri) ?: return null
        return try {
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (isImageName(entry.name)) {
                        return readCapped(zip, MAX_THUMB_ENTRY_BYTES)
                    }
                    entry = zip.nextEntry
                }
                null
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { input.close() }
        }
    }

    private fun readCapped(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Decodifica la imagen [index] muestreada para que su ancho quede entre
     * el objetivo y el doble (nunca a resolución completa) en el hilo de
     * trabajo. No toca caché ni generación: eso lo decide quien llama.
     */
    private fun renderImageOnWorker(index: Int, targetWidthPx: Int): Bitmap? {
        val zip = zipFile ?: return null
        val name = entryNames.getOrNull(index) ?: return null
        return try {
            val entry = zip.getEntry(name) ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sample = sampleSizeFor(bounds.outWidth, targetWidthPx)

            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            var bitmap = zip.getInputStream(entry).use {
                BitmapFactory.decodeStream(it, null, options)
            }
            if (bitmap == null) {
                val argb = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                bitmap = zip.getInputStream(entry).use {
                    BitmapFactory.decodeStream(it, null, argb)
                }
            }
            if (bitmap != null && bitmap.width > targetWidthPx * 1.25f) {
                val height = (bitmap.height.toFloat() * targetWidthPx / bitmap.width)
                    .toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(bitmap, targetWidthPx, height, true)
                if (scaled !== bitmap) {
                    runCatching { bitmap.recycle() }
                }
                bitmap = scaled
            }
            bitmap
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
    }

    /** Marca renders pendientes como obsoletos sin cerrar el documento. */
    fun cancelPending() {
        generation.incrementAndGet()
    }

    override fun close() {
        generation.incrementAndGet()
        docGeneration.incrementAndGet()
        isOpen = false
        pageCount = 0
        if (!executor.isShutdown) {
            executor.execute { closeArchive() }
        }
        recycleCacheBitmaps()
    }

    override fun destroy() {
        generation.incrementAndGet()
        docGeneration.incrementAndGet()
        isOpen = false
        pageCount = 0
        if (!executor.isShutdown) {
            executor.execute { closeArchive() }
            executor.shutdown()
        }
        recycleCacheBitmaps()
    }

    // ------------------------------------------------------------------
    // Hilo de trabajo
    // ------------------------------------------------------------------

    /** Cierra el ZIP y borra la copia temporal. Solo desde el hilo de trabajo. */
    private fun closeArchive() {
        try {
            zipFile?.close()
        } catch (e: Exception) {
            // Ignorar: estamos cerrando.
        }
        zipFile = null
        entryNames = emptyList()
        try {
            cachedFile?.delete()
        } catch (e: Exception) {
            // Si falla, quedará en la caché hasta que el sistema la limpie.
        }
        cachedFile = null
    }

    private fun isCurrent(gen: Int): Boolean = gen == generation.get()

    /** Recicla todos los bitmaps de la caché. El llamante ya limpió la vista. */
    private fun recycleCacheBitmaps() {
        // Vaciar antes de reciclar (ver PdfDocumentController): LruCache
        // recalcula sizeOf y un bitmap reciclado puede dar otro tamaño.
        val snapshot = cache.snapshot()
        cache.evictAll()
        cacheTargets.clear()
        for (bitmap in snapshot.values) {
            if (!bitmap.isRecycled) {
                runCatching { bitmap.recycle() }
            }
        }
    }

    private fun cacheSizeBytes(): Int {
        val sixth = Runtime.getRuntime().maxMemory() / 6
        val min = 6L * 1024 * 1024
        val max = 48L * 1024 * 1024
        return sixth.coerceIn(min, max).toInt()
    }

    /** inSampleSize para que el ancho decodificado quede en [target, 2*target). */
    private fun sampleSizeFor(sourceWidth: Int, targetWidthPx: Int): Int {
        var sample = 1
        while (sourceWidth / (sample * 2) >= targetWidthPx) {
            sample *= 2
        }
        return sample
    }

    /** Comparación natural: tramos numéricos como números ("p2" < "p10"). */
    private fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var na = 0L
                var nb = 0L
                while (i < a.length && a[i].isDigit()) {
                    na = na * 10 + (a[i] - '0')
                    i++
                }
                while (j < b.length && b[j].isDigit()) {
                    nb = nb * 10 + (b[j] - '0')
                    j++
                }
                if (na != nb) return if (na < nb) -1 else 1
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la.compareTo(lb)
                i++
                j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }

    private fun isImageName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return IMAGE_EXTENSIONS.any { lower.endsWith(it) }
    }

    companion object {
        private const val OPEN_TIMEOUT_SECONDS = 20L
        private const val MIN_TARGET_WIDTH_PX = 64
        private const val MAX_TARGET_WIDTH_PX = 2048
        private const val MIN_THUMB_WIDTH_PX = 64
        private const val MAX_THUMB_WIDTH_PX = 384
        private const val MAX_THUMB_ENTRY_BYTES = 8 * 1024 * 1024
        private const val COPY_BUFFER_BYTES = 64 * 1024

        private val IMAGE_EXTENSIONS = listOf(
            ".jpg", ".jpeg", ".png", ".webp", ".bmp", ".gif"
        )
    }
}
