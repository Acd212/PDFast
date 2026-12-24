package org.pdfast

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.InputType
import android.util.Log
import android.util.LruCache
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.window.OnBackInvokedDispatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Actividad principal y única de PDFast (framework puro, sin AndroidX).
 *
 * Estados: EMPTY (biblioteca inicial), LOADING, READING y ERROR.
 * Al arrancar siempre se muestra la biblioteca; el último PDF ya no se reabre
 * solo (si se toca y es el `prefs.lastUri`, se restaura su página y zoom).
 * La rotación no recrea la actividad (`configChanges` en el manifest): al
 * cambiar el tamaño de la vista se re-renderiza la página a un nuevo ancho
 * conservando página y zoom relativo.
 * Con zoom ~1, deslizar sobre la página en el eje del documento (horizontal
 * o vertical, persistido por PDF en Prefs y heredado del global) cambia de
 * página; la alternativa accesible (botones, volumen y saltador) se mantiene.
 */
class MainActivity : Activity() {

    private enum class State {
        EMPTY,
        LOADING,
        READING,
        ERROR
    }

    // Fila de la lista de la biblioteca: cabecera de sección o PDF.
    private enum class LibraryRowType {
        HEADER,
        PDF
    }

    private data class LibraryItem(
        val type: LibraryRowType,
        val title: String,
        val subtitle: String = "",
        val uri: String? = null,
        /** URI de árbol de su carpeta; null en filas de Recientes. */
        val folderUri: String? = null,
        val isRecent: Boolean = false,
        val isFavorite: Boolean = false
    )

    // Fila de presentación de la biblioteca para el ListView: en modo LIST
    // cada item lógico es una cabecera o un PDF; en modo CARDS los PDFs
    // consecutivos de una sección forman filas Grid de varias columnas.
    private sealed class LibraryRow {
        data class Header(val title: String) : LibraryRow()
        data class Pdf(val item: LibraryItem) : LibraryRow()
        data class Grid(val cells: List<LibraryItem?>) : LibraryRow()
    }

    // Vistas de una tarjeta (modo CARDS), guardadas en el tag de la tarjeta
    // para reutilizarlas al reciclar filas sin buscarlas de nuevo.
    private class CardHolder(
        val thumb: ImageView,
        val placeholder: ImageView,
        val favoriteButton: ImageButton,
        val title: TextView,
        val subtitle: TextView
    )

    private lateinit var prefs: Prefs
    private lateinit var pdfController: PdfDocumentController
    private lateinit var comicController: ComicDocumentController

    // Fuente activa del documento abierto (PDF o CBZ).
    private lateinit var controller: PageSource

    private lateinit var pageView: PdfPageView
    private lateinit var emptyLayout: LinearLayout
    private lateinit var loadingText: TextView
    private lateinit var renderErrorText: TextView
    private lateinit var errorLayout: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var bottomBar: LinearLayout
    private lateinit var previousButton: ImageButton
    private lateinit var nextButton: ImageButton
    private lateinit var pageIndicator: TextView
    private lateinit var fullscreenButton: ImageButton
    private lateinit var readerOptionsButton: ImageButton
    private lateinit var openAnotherButton: ImageButton
    private lateinit var libraryAddButton: ImageButton

    // Modo continuo: tira de páginas en un ScrollView con carga bajo demanda.
    // Solo hay UNA petición de página en vuelo: el controlador invalida la
    // anterior con cada requestPage, así que se piden de una en una.
    private lateinit var continuousHScroll: PinchHorizontalScrollView
    private lateinit var continuousScroll: ScrollView
    private lateinit var continuousPages: LinearLayout
    private val continuousViews = mutableListOf<ImageView>()
    private var continuousAspects = FloatArray(0)
    private val continuousPending = ArrayDeque<Int>()
    private var continuousInFlight = -1
    // Zoom con pinch en la tira continua (0.2x-4x): ensancha las páginas y el
    // ScrollView, y el HorizontalScrollView permite moverse en horizontal.
    private lateinit var continuousScaleDetector: ScaleGestureDetector
    private var continuousZoom = 1f
    private var continuousContentWidth = 0
    // Páginas de la ventana que deben re-renderizarse al ancho nuevo tras
    // un pinch: se mantienen visibles (con el bitmap viejo escalado) hasta
    // que llega el render nuevo, sin vaciar la tira (eso parpadeaba).
    private val continuousStale = HashSet<Int>()
    // Pinch en vivo: durante el gesto solo se aplica scaleX/scaleY y
    // translation sobre continuousPages (sin tocar layoutParams ni pedir
    // re-layout cada frame). Al soltar se consolida una sola vez el ancho,
    // los altos y el scroll, anclado al punto de los dedos.
    private var continuousLayoutLocked = false
    private var continuousZoomConsolidating = false
    private var continuousPinchBaseZoom = 1f
    private var continuousPinchBaseWidth = 0
    private var continuousPinchStartX = 0f
    private var continuousPinchStartY = 0f
    private var continuousPinchCurrentX = 0f
    private var continuousPinchCurrentY = 0f
    private var continuousPinchPivotX = 0f
    private var continuousPinchPivotY = 0f
    private var continuousPinchPagesLeft = 0f
    private var continuousPinchScrollTop = 0f
    private var continuousPinchAnchorY = 0f
    // Scroll pendiente a aplicar cuando la tira ya está medida con los altos
    // nuevos (vertical y horizontal); -1 = nada pendiente.
    private var pendingContinuousScrollTarget = -1
    private var pendingContinuousScrollXTarget = -1
    // Compensación de scroll por cambios de alto asíncronos de páginas que
    // quedan por encima del viewport (se aplica tras el layout, sin saltos).
    private var pendingContinuousScrollDeltaY = 0

    // Lector EPUB: se muestra en un WebView y se navega por capítulos del
    // spine. lastPage se reutiliza como capítulo recordado.
    private lateinit var epubWebView: WebView
    private var epubBook: EpubBook? = null
    private var epubChapterIndex = 0

    // Nombre visible del documento en lectura (para marcar favorito si no
    // hay nombre guardado se consulta el proveedor); se limpia al cerrar.
    private var currentDocumentName: String = ""

    // Último modo pantalla completa aplicado a las barras del sistema.
    private var isFullscreenApplied: Boolean = false

    // Inset inferior real de la barra de navegación (Android 15+): lo mide el
    // listener de mainRoot y la barra del lector lo usa como margen inferior.
    private var navigationBarInsetPx = 0

    // Biblioteca (estado EMPTY): lista, vacio centrado, busqueda y escaneo.
    private lateinit var libraryList: ListView
    private lateinit var libraryEmptyLayout: LinearLayout
    private lateinit var libraryEmptyText: TextView
    private lateinit var libraryScanningLayout: LinearLayout
    private lateinit var libraryAdapter: LibraryAdapter
    private lateinit var libraryExecutor: ExecutorService
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scanGeneration = AtomicInteger(0)
    private var libraryScannedPdfs: List<ScannedPdf> = emptyList()
    private var libraryFolderNames: Map<String, String> = emptyMap()
    private var libraryInaccessibleFolders: Set<String> = emptySet()
    private val libraryItems = mutableListOf<LibraryItem>()
    private val libraryRows = mutableListOf<LibraryRow>()

    // Miniaturas de portada de las tarjetas: caché LRU en memoria (byteCount
    // como tamaño, tope de 1/16 de la RAM del proceso acotado a 2-12 MiB),
    // URIs en vuelo (una sola petición por PDF) y vistas ligadas débiles a
    // las que aplicar la miniatura cuando llegue (las filas se reciclan).
    private val thumbCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 16)
            .coerceIn(2L * 1024 * 1024, 12L * 1024 * 1024)
            .toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val thumbInFlight = HashSet<String>()
    private val boundThumbViews = ArrayList<WeakReference<ImageView>>()

    private var state: State = State.EMPTY
    private var currentPage: Int = 0

    // Barra inferior visible u oculta en lectura (toque simple sobre la página).
    private var controlsVisible: Boolean = true

    // Aviso de ayuda mostrado una sola vez por sesión al ocultar la barra.
    private var controlsHintShown: Boolean = false

    // Ancho de render usado en la última petición; detecta cambios por rotación.
    private var lastTargetWidthPx: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Pantalla encendida mientras se lee.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Tema (oscuro/claro + acento) antes de inflar: los ?attr/pdf... de
        // layouts y drawables se resuelven con él.
        prefs = Prefs(this)
        applyThemeFromPrefs()

        setContentView(R.layout.activity_main)

        pdfController = PdfDocumentController(contentResolver)
        comicController = ComicDocumentController(this)
        controller = pdfController

        pageView = findViewById(R.id.pageView)
        emptyLayout = findViewById(R.id.emptyLayout)
        loadingText = findViewById(R.id.loadingText)
        renderErrorText = findViewById(R.id.renderErrorText)
        errorLayout = findViewById(R.id.errorLayout)
        errorText = findViewById(R.id.errorText)
        bottomBar = findViewById(R.id.bottomBar)
        previousButton = findViewById(R.id.previousButton)
        nextButton = findViewById(R.id.nextButton)
        pageIndicator = findViewById(R.id.pageIndicator)
        fullscreenButton = findViewById(R.id.fullscreenButton)
        readerOptionsButton = findViewById(R.id.readerOptionsButton)
        openAnotherButton = findViewById(R.id.openAnotherButton)
        libraryAddButton = findViewById(R.id.libraryAddButton)
        continuousHScroll = findViewById(R.id.continuousHScroll)
        continuousScroll = findViewById(R.id.continuousScroll)
        continuousPages = findViewById(R.id.continuousPages)
        // El pinch en vivo escala continuousPages con scaleX/scaleY sin
        // re-layout: hay que dejar dibujar el contenido escalado fuera de los
        // límites de la tira (los ScrollView lo recortarían por defecto).
        continuousHScroll.clipChildren = false
        continuousHScroll.clipToPadding = false
        continuousScroll.clipChildren = false
        continuousScroll.clipToPadding = false
        continuousPages.clipChildren = false
        continuousPages.clipToPadding = false
        continuousScroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            onContinuousScroll(scrollY)
        }
        // Los scrolls pendientes del zoom (y la compensación por altos
        // asíncronos) se aplican cuando la tira ya está medida con los altos
        // nuevos; antes se recortarían contra el alto viejo.
        continuousPages.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val delta = pendingContinuousScrollDeltaY
            if (delta != 0) {
                pendingContinuousScrollDeltaY = 0
                if (!continuousScaleDetector.isInProgress && !continuousLayoutLocked) {
                    continuousScroll.scrollTo(0, continuousScroll.scrollY + delta)
                }
            }
            val targetY = pendingContinuousScrollTarget
            val targetX = pendingContinuousScrollXTarget
            if (targetY >= 0 || targetX >= 0) {
                pendingContinuousScrollTarget = -1
                pendingContinuousScrollXTarget = -1
                if (targetX >= 0) continuousHScroll.scrollTo(targetX, 0)
                if (targetY >= 0) continuousScroll.scrollTo(0, targetY)
            }
            if (continuousZoomConsolidating) {
                finishContinuousZoomConsolidation()
            }
        }
        continuousScaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (continuousViews.isEmpty() || continuousContentWidth <= 0) return false
                    // Geometría actual sin transformaciones: ancla del pinch
                    // en el punto de los dedos (vertical y horizontal).
                    resetContinuousLiveTransform()
                    continuousPinchBaseZoom = continuousZoom.coerceAtLeast(0.01f)
                    continuousPinchBaseWidth = continuousContentWidth
                    continuousPinchStartX = detector.focusX
                    continuousPinchStartY = detector.focusY
                    continuousPinchCurrentX = detector.focusX
                    continuousPinchCurrentY = detector.focusY
                    val pagesLoc = IntArray(2)
                    continuousPages.getLocationInWindow(pagesLoc)
                    val hLoc = IntArray(2)
                    continuousHScroll.getLocationInWindow(hLoc)
                    val scrollLoc = IntArray(2)
                    continuousScroll.getLocationInWindow(scrollLoc)
                    continuousPinchPagesLeft = (pagesLoc[0] - hLoc[0]).toFloat()
                    continuousPinchScrollTop = (scrollLoc[1] - hLoc[1]).toFloat()
                    continuousPinchPivotX = detector.focusX - continuousPinchPagesLeft
                    continuousPinchPivotY = detector.focusY - (pagesLoc[1] - hLoc[1])
                    continuousPinchAnchorY = continuousPinchPivotY
                    continuousLayoutLocked = true
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (!continuousLayoutLocked || continuousViews.isEmpty()) return true
                    val newZoom = (continuousZoom * detector.scaleFactor)
                        .coerceIn(MIN_CONTINUOUS_ZOOM, MAX_CONTINUOUS_ZOOM)
                    if (Math.abs(newZoom - continuousZoom) > 0.0005f) {
                        continuousZoom = newZoom
                    }
                    applyContinuousLiveTransform(detector.focusX, detector.focusY)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    endContinuousPinch()
                }
            }
        )
        // La vista alimenta el detector con todos los eventos y consume el
        // gesto solo mientras hay pinch (ver PinchHorizontalScrollView).
        continuousHScroll.scaleDetector = continuousScaleDetector
        epubWebView = findViewById(R.id.epubWebView)
        epubWebView.settings.apply {
            // EPUB local de confianza: sin JavaScript y solo acceso a archivos.
            javaScriptEnabled = false
            allowFileAccess = true
            builtInZoomControls = false
            displayZoomControls = false
            loadWithOverviewMode = false
            useWideViewPort = false
        }
        // Fondo blanco: los EPUB suelen asumir papel claro para su texto.
        epubWebView.setBackgroundColor(android.graphics.Color.WHITE)
        // En EPUB la barra también se oculta con un toque simple: el
        // detector escucha los eventos sin consumirlos (scroll y enlaces
        // siguen funcionando).
        val epubTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    toggleControlsVisibility()
                    return true
                }
            }
        )
        epubWebView.setOnTouchListener { _, event ->
            epubTapDetector.onTouchEvent(event)
            false
        }
        libraryList = findViewById(R.id.libraryList)
        libraryEmptyLayout = findViewById(R.id.libraryEmptyLayout)
        libraryEmptyText = findViewById(R.id.libraryEmptyText)
        libraryScanningLayout = findViewById(R.id.libraryScanningLayout)

        // Executor único para escanear la biblioteca (apagado en onDestroy).
        libraryExecutor = Executors.newSingleThreadExecutor()
        libraryAdapter = LibraryAdapter()
        libraryList.adapter = libraryAdapter

        libraryAddButton.setOnClickListener { showAddDocumentOptions() }

        // Insets de las barras del sistema (Android 15+ dibuja a pantalla
        // completa por defecto): la biblioteca y el botón flotante se apartan
        // de la barra de estado y de la de navegación. Solo desde API 35,
        // donde el edge-to-edge es obligatorio; antes el sistema ya encaja el
        // contenido y aplicar los insets lo desplazaría dos veces.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val rootView = findViewById<View>(R.id.mainRoot)
            val baseEmptyPadding = intArrayOf(
                emptyLayout.paddingStart,
                emptyLayout.paddingTop,
                emptyLayout.paddingEnd,
                emptyLayout.paddingBottom
            )
            val fabLayoutParams = libraryAddButton.layoutParams as FrameLayout.LayoutParams
            val baseFabBottomMargin = fabLayoutParams.bottomMargin
            rootView.setOnApplyWindowInsetsListener { _, insets ->
                val topInset = insets.systemWindowInsetTop
                val bottomInset = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                navigationBarInsetPx = bottomInset
                emptyLayout.setPaddingRelative(
                    baseEmptyPadding[0],
                    baseEmptyPadding[1] + topInset,
                    baseEmptyPadding[2],
                    baseEmptyPadding[3] + bottomInset
                )
                fabLayoutParams.bottomMargin = baseFabBottomMargin + bottomInset
                libraryAddButton.layoutParams = fabLayoutParams
                updateBottomBarInset()
                insets
            }
        }

        openAnotherButton.setOnClickListener { closeDocument() }
        findViewById<Button>(R.id.errorOpenButton).setOnClickListener { launchPdfPicker() }
        findViewById<Button>(R.id.errorLibraryButton).setOnClickListener { closeDocument() }
        findViewById<ImageButton>(R.id.settingsButton)
            .setOnClickListener { showSettingsDialog() }
        previousButton.setOnClickListener { goToPage(currentPage - 1) }
        nextButton.setOnClickListener { goToPage(currentPage + 1) }
        pageIndicator.setOnClickListener { showGoToPageDialog() }
        fullscreenButton.setOnClickListener { toggleFullscreenReading() }
        updateFullscreenButton()
        // Las acciones del lector (favorito, orientación, deslizamiento,
        // compartir y volver) se agrupan en un solo menú.
        readerOptionsButton.setOnClickListener { showReaderOptionsDialog() }

        // Persistir el zoom en cuanto termina un gesto (onPause también lo guarda).
        pageView.onZoomChangedListener = { zoom ->
            if (state == State.READING) {
                prefs.lastZoom = zoom
            }
        }

        // Al rotar cambia el ancho útil: re-renderizar conservando zoom relativo.
        pageView.onSizeChangedListener = { _, _ -> onPageViewResized() }

        // Toque simple sobre la página (en lectura): mostrar/ocultar la barra.
        // El GestureDetector distingue el toque de un arrastre/pan y del doble toque.
        pageView.onSingleTapListener = { toggleControlsVisibility() }

        // Eje de deslizamiento por defecto (el global guardado) y cambio de
        // página por gesto; al abrir cada PDF se aplica el suyo (ver
        // applySwipeOrientationForDocument).
        pageView.setSwipeHorizontal(prefs.swipeOrientation == Prefs.SWIPE_HORIZONTAL)
        pageView.onPageSwipeListener = { forward ->
            if (state == State.READING) {
                pageView.prepareEnterFromEdge(forward)
                goToPage(if (forward) currentPage + 1 else currentPage - 1)
            }
        }

        // La altura real de la barra puede cambiar (medida, indicador en dos
        // líneas...) o su margen inferior (inset de navegación en Android 15+):
        // al cambiar, reaplicar el inset exacto en PdfPageView. Aquí no se toca
        // la visibilidad (eso lo hace applyControlsVisibility), así no hay
        // bucle entre visibilidad, layout e inset.
        bottomBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val insetPx = if (state == State.READING && controlsVisible &&
                bottomBar.visibility == View.VISIBLE
            ) {
                val barMargin =
                    (bottomBar.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin ?: 0
                (bottom - top) + barMargin
            } else {
                0
            }
            pageView.setBottomInset(insetPx)
        }

        // Modo de ajuste guardado, aplicado antes de abrir cualquier documento.
        pageView.setFitMode(fitModeFromPrefs())

        // Predictive back (Android 13+): registrar el callback propio hace
        // que atrás pase por handleBack en vez de cerrar la actividad.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { handleBack() }
        }

        // Al arrancar siempre se muestra la biblioteca (EMPTY): ya no se
        // reabre el último PDF automáticamente. El escaneo va en segundo plano.
        setState(State.EMPTY)
        rebuildLibraryItems()
        refreshLibrary()

        // Intento entrante ("Abrir con..."): abrir el documento solicitado.
        // Solo en la creación inicial para no reabrirlo al rotar o al recrear
        // la actividad por cambio de tema/acento.
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    // ------------------------------------------------------------------
    // Tema (oscuro/claro y color de acento)
    // ------------------------------------------------------------------

    /**
     * Aplica el tema base y el acento guardados. Debe llamarse en onCreate
     * ANTES de setContentView: layouts y drawables usan ?attr/pdf... y se
     * resuelven con este tema al inflarse.
     */
    private fun applyThemeFromPrefs() {
        val light = prefs.themeMode == Prefs.THEME_LIGHT
        try {
            setTheme(if (light) R.style.AppTheme_Light else R.style.AppTheme)
            // applyStyle (API 23, minSdk) superpone la paleta de acento al base.
            theme.applyStyle(accentOverlayRes(prefs.accentColor), true)
            if (light) {
                // En claro, el acento como texto/icono se oscurece para leerse.
                theme.applyStyle(accentLightOverlayRes(prefs.accentColor), true)
            }
            // El decorado pudo crearse antes con el tema del manifiesto (oscuro):
            // fijar la barra de estado del tema elegido.
            window.statusBarColor = if (light) {
                themeColor(R.attr.pdfBackground)
            } else {
                themeColor(R.attr.pdfBackgroundDeep)
            }
        } catch (e: Exception) {
            // Una preferencia de tema no debe tumbar la app: volver al tema
            // oscuro por defecto con el acento ámbar.
            Log.e(TAG, "No se pudo aplicar el tema guardado; usando el oscuro", e)
            setTheme(R.style.AppTheme)
            theme.applyStyle(R.style.Accent_Amber, true)
        }
    }

    private fun accentOverlayRes(accent: String): Int = when (accent) {
        Prefs.ACCENT_BLUE -> R.style.Accent_Blue
        Prefs.ACCENT_GREEN -> R.style.Accent_Green
        Prefs.ACCENT_ROSE -> R.style.Accent_Rose
        Prefs.ACCENT_VIOLET -> R.style.Accent_Violet
        Prefs.ACCENT_TEAL -> R.style.Accent_Teal
        else -> R.style.Accent_Amber
    }

    private fun accentLightOverlayRes(accent: String): Int = when (accent) {
        Prefs.ACCENT_BLUE -> R.style.Accent_Blue_Light
        Prefs.ACCENT_GREEN -> R.style.Accent_Green_Light
        Prefs.ACCENT_ROSE -> R.style.Accent_Rose_Light
        Prefs.ACCENT_VIOLET -> R.style.Accent_Violet_Light
        Prefs.ACCENT_TEAL -> R.style.Accent_Teal_Light
        else -> R.style.Accent_Amber_Light
    }

    /** Nombre visible (traducido) de un acento guardado. */
    private fun accentLabel(accent: String): String = getString(
        when (accent) {
            Prefs.ACCENT_BLUE -> R.string.accent_blue
            Prefs.ACCENT_GREEN -> R.string.accent_green
            Prefs.ACCENT_ROSE -> R.string.accent_rose
            Prefs.ACCENT_VIOLET -> R.string.accent_violet
            Prefs.ACCENT_TEAL -> R.string.accent_teal
            else -> R.string.accent_amber
        }
    )

    /** Color resuelto del tema actual para un atributo ?attr/pdf... */
    private fun themeColor(attrRes: Int): Int {
        val typed = obtainStyledAttributes(intArrayOf(attrRes))
        return try {
            typed.getColor(0, 0)
        } finally {
            typed.recycle()
        }
    }

    /** Selector de tema oscuro/claro: guarda y recrea para reaplicarlo. */
    private fun showThemeDialog() {
        val modes = arrayOf(Prefs.THEME_DARK, Prefs.THEME_LIGHT)
        val labels = arrayOf(
            getString(R.string.settings_theme_dark),
            getString(R.string.settings_theme_light)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_theme_title)
            .setSingleChoiceItems(labels, modes.indexOf(prefs.themeMode)) { dialog, which ->
                dialog.dismiss()
                if (modes[which] != prefs.themeMode) {
                    prefs.themeMode = modes[which]
                    scheduleRecreate()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Selector de acento: guarda y recrea para reaplicarlo. */
    private fun showAccentDialog() {
        val labels = Prefs.ACCENT_COLORS.map { accentLabel(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_accent_title)
            .setSingleChoiceItems(
                labels,
                Prefs.ACCENT_COLORS.indexOf(prefs.accentColor)
            ) { dialog, which ->
                dialog.dismiss()
                val chosen = Prefs.ACCENT_COLORS[which]
                if (chosen != prefs.accentColor) {
                    prefs.accentColor = chosen
                    scheduleRecreate()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Recrea la actividad FUERA del despacho del clic del diálogo: hacerlo
     * dentro del callback puede dejar la ventana del diálogo a medio cerrar
     * en algunas implementaciones de fabricante.
     */
    private fun scheduleRecreate() {
        window.decorView.post { recreate() }
    }

    // ------------------------------------------------------------------
    // Apertura de documentos (SAF e intents externos)
    // ------------------------------------------------------------------

    /**
     * Abre un documento recibido desde otra app (ACTION_VIEW, "Abrir con..."):
     * el explorador de archivos entrega un content:// (o file://) con permiso
     * temporal de lectura. Si el permiso es persistible se toma para que el
     * documento siga disponible en Recientes; si no, se abre igualmente en
     * esta sesión. El formato se decide en openDocument por el nombre, así
     * que si el proveedor no da extensión se deduce del MIME.
     */
    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        if (state == State.LOADING) return
        val uri = intent.data ?: return
        if ((intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
            takePersistablePermission(uri)
        }
        val displayName = resolveIncomingDocumentName(uri)
        // Si ya había un documento abierto (onNewIntent), cerrarlo antes para
        // no mezclar el estado del lector (EPUB/PDF/CBZ) con el nuevo.
        if (state == State.READING || state == State.ERROR) {
            closeDocument()
        }
        openDocument(
            uri = uri,
            restorePage = 0,
            restoreZoom = Prefs.DEFAULT_ZOOM,
            isAutomaticReopen = false,
            displayName = displayName
        )
    }

    /**
     * Nombre con extensión reconocible para que openDocument distinga PDF,
     * CBZ y EPUB aunque el proveedor dé un MIME genérico (zip/octet-stream)
     * o un nombre sin extensión.
     */
    private fun resolveIncomingDocumentName(uri: Uri): String {
        val base = queryDisplayName(uri)?.trim()?.ifEmpty { null }
            ?: uri.lastPathSegment?.trim()?.ifEmpty { null }
            ?: uri.toString()
        val lower = base.lowercase(java.util.Locale.ROOT)
        val hasKnownExtension = lower.endsWith(".pdf") ||
            lower.endsWith(".cbz") ||
            lower.endsWith(".epub")
        if (hasKnownExtension) return base
        val suffix = when (contentResolver.getType(uri)?.lowercase(java.util.Locale.ROOT)) {
            "application/pdf" -> ".pdf"
            "application/epub+zip" -> ".epub"
            "application/vnd.comicbook+zip", "application/x-cbz" -> ".cbz"
            else -> return base
        }
        return base + suffix
    }

    private fun launchPdfPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // */* + lista de MIME: PDF y cómics CBZ (el proveedor de
            // almacenamiento a veces etiqueta el CBZ como zip u octet-stream).
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/pdf",
                    "application/vnd.comicbook+zip",
                    "application/x-cbz",
                    "application/zip",
                    "application/epub+zip"
                )
            )
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            startActivityForResult(intent, REQUEST_OPEN_PDF)
        } catch (e: ActivityNotFoundException) {
            showOpenError(getString(R.string.error_no_picker))
        }
    }

    /** Selector de carpeta (SAF árbol) para añadirla a la biblioteca. */
    private fun launchFolderPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            startActivityForResult(intent, REQUEST_OPEN_FOLDER)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.error_no_picker, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return

        when (requestCode) {
            REQUEST_OPEN_PDF -> {
                val uri = data?.data ?: return
                // Permiso persistente: sin esto el URI deja de servir tras reiniciar.
                takePersistablePermission(uri)
                openDocument(
                    uri = uri,
                    restorePage = 0,
                    restoreZoom = Prefs.DEFAULT_ZOOM,
                    isAutomaticReopen = false,
                    displayName = queryDisplayName(uri) ?: uri.toString()
                )
            }
            REQUEST_OPEN_FOLDER -> {
                val uri = data?.data ?: return
                takePersistablePermission(uri)
                if (prefs.addLibraryFolder(uri.toString())) {
                    refreshLibrary()
                } else {
                    // Ya estaba: no duplicar, pero refrescar por si acaso.
                    Toast.makeText(this, R.string.library_folder_already, Toast.LENGTH_SHORT).show()
                    refreshLibrary()
                }
            }
            else -> return
        }
    }

    /**
     * Toma el permiso persistente de lectura y, si el proveedor lo concede,
     * también el de escritura (necesario para borrar desde la biblioteca).
     * Si no hay escritura, el documento funciona igual en modo lectura.
     */
    private fun takePersistablePermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            return
        } catch (e: Exception) {
            // Sin permiso de escritura: intentar al menos el de lectura.
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            // Si el proveedor no lo concede, el documento sirve en esta sesión
            // igualmente; simplemente puede no sobrevivir a un reinicio.
        }
    }

    /** Nombre visible de un documento SAF, o null si no se puede consultar. */
    private fun queryDisplayName(uri: Uri): String? {
        val cursor = try {
            contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )
        } catch (e: Exception) {
            null
        } ?: return null
        return cursor.use {
            if (!it.moveToFirst()) {
                null
            } else {
                val index = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (index >= 0) it.getString(index)?.trim()?.ifEmpty { null } else null
            }
        }
    }

    /**
     * Abre un documento y lo lleva a la pantalla de lectura.
     * [restorePage]/[restoreZoom]: al tocar en la biblioteca el PDF que sigue
     * siendo `prefs.lastUri` se restauran su página y zoom; en cualquier otro
     * caso se empieza en la página 0 con zoom 1. [displayName] es el nombre
     * visible para guardarlo en Recientes si la apertura tiene éxito.
     * [isAutomaticReopen] queda sin uso desde la biblioteca, pero se conserva
     * la firma por compatibilidad con el flujo anterior.
     */
    private fun openDocument(
        uri: Uri,
        restorePage: Int,
        restoreZoom: Float,
        isAutomaticReopen: Boolean,
        displayName: String = ""
    ) {
        // Desvincular el bitmap visible ANTES de que el controlador recicle
        // la caché del documento anterior (evita dibujar bitmaps reciclados).
        pageView.setBitmap(null, true)
        // Documento nuevo: la barra vuelve a mostrarse.
        controlsVisible = true
        renderErrorText.visibility = View.GONE

        setState(State.LOADING)

        // Elegir la fuente según el tipo de archivo: PDF (PdfRenderer) o
        // cómic CBZ (ZIP de imágenes).
        val docName = displayName.trim().ifEmpty {
            queryDisplayName(uri) ?: uri.lastPathSegment ?: uri.toString()
        }
        if (isEpubName(docName)) {
            openEpub(uri, displayName, restorePage)
            return
        }
        controller = if (isComicName(docName)) comicController else pdfController

        // Apertura síncrona y rápida: el trabajo pesado ocurre en el hilo del
        // controlador; aquí solo se espera el resultado con timeout.
        val result = controller.openWithResult(uri)

        when (result) {
            OpenResult.SUCCESS -> {
                if (controller.pageCount <= 0) {
                    handleOpenFailure(openErrorMessage(), isAutomaticReopen)
                    return
                }
                prefs.lastUri = uri.toString()
                // Recientes: el más nuevo primero, sin duplicados (máx. 8).
                val recentName = displayName.trim().ifEmpty {
                    queryDisplayName(uri) ?: uri.lastPathSegment ?: uri.toString()
                }
                prefs.addRecentPdf(uri.toString(), recentName)
                currentDocumentName = recentName
                // Modo guardado antes de pedir la página; luego el callback
                // hace setBitmap(reset=true) y reaplica el zoom restaurado
                // sobre la escala base de este modo.
                pageView.setFitMode(fitModeFromPrefs())
                currentPage = restorePage.coerceIn(0, controller.pageCount - 1)
                prefs.lastPage = currentPage
                prefs.lastZoom = restoreZoom.coerceIn(Prefs.MIN_ZOOM, Prefs.MAX_ZOOM)
                setState(State.READING)
                updatePageIndicatorAndButtons()
                applySwipeOrientationForDocument(uri.toString())
                if (isContinuousMode()) {
                    buildContinuousPages()
                } else {
                    requestCurrentPage(
                        resetZoom = true,
                        applyZoomAfter = restoreZoom.coerceIn(Prefs.MIN_ZOOM, Prefs.MAX_ZOOM)
                    )
                }
            }
            OpenResult.PASSWORD_PROTECTED -> {
                handleOpenFailure(getString(R.string.error_password), isAutomaticReopen)
            }
            OpenResult.ERROR -> {
                handleOpenFailure(openErrorMessage(), isAutomaticReopen)
            }
        }
    }

    /**
     * Fallo de apertura: se olvida solo el último documento (URI/página/zoom),
     * NUNCA la biblioteca ni los recientes, y se muestra la pantalla de error
     * (desde ahí se puede volver a la biblioteca o abrir otro archivo).
     */
    /**
     * Abre un EPUB: lo descomprime en caché, lo muestra en el WebView y
     * navega por capítulos (spine). Reutiliza lastPage como capítulo
     * recordado, igual que la página de un PDF.
     */
    private fun openEpub(uri: Uri, displayName: String, restoreChapter: Int) {
        val book = EpubDocument.open(this, uri)
        if (book == null) {
            handleOpenFailure(getString(R.string.error_open_epub), false)
            return
        }
        epubBook = book
        prefs.lastUri = uri.toString()
        val recentName = displayName.trim().ifEmpty {
            queryDisplayName(uri) ?: uri.lastPathSegment ?: uri.toString()
        }
        prefs.addRecentPdf(uri.toString(), recentName)
        currentDocumentName = recentName
        setState(State.READING)
        epubChapterIndex = restoreChapter.coerceIn(0, book.chapters.size - 1)
        loadEpubChapter(epubChapterIndex)
    }

    /** Carga un capítulo del EPUB en el WebView y actualiza barra/indicador. */
    private fun loadEpubChapter(index: Int) {
        val book = epubBook ?: return
        val chapter = book.chapters.getOrNull(index) ?: return
        epubChapterIndex = index
        prefs.lastPage = index
        val file = File(book.baseDir, chapter.href)
        if (!file.isFile) return
        epubWebView.loadUrl(Uri.fromFile(file).toString())
        updatePageIndicatorAndButtons()
    }

    /** Índice del EPUB: elegir capítulo por título. */
    private fun showEpubTocDialog() {
        val book = epubBook ?: return
        val titles = book.chapters.map { it.title }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.epub_toc)
            .setSingleChoiceItems(titles, epubChapterIndex) { dialog, which ->
                dialog.dismiss()
                loadEpubChapter(which)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun handleOpenFailure(message: String, isAutomaticReopen: Boolean) {
        prefs.clearLastDocument()
        currentPage = 0
        showOpenError(message)
    }

    private fun showOpenError(message: String) {
        errorText.text = message
        setState(State.ERROR)
    }

    // ------------------------------------------------------------------
    // Lectura y navegación
    // ------------------------------------------------------------------

    private fun goToPage(index: Int) {
        val book = epubBook
        if (book != null) {
            if (book.chapters.isNotEmpty()) {
                loadEpubChapter(index.coerceIn(0, book.chapters.size - 1))
            }
            return
        }
        if (state != State.READING || !controller.isOpen) return
        val target = index.coerceIn(0, (controller.pageCount - 1).coerceAtLeast(0))
        if (isContinuousMode()) {
            currentPage = target
            prefs.lastPage = currentPage
            updatePageIndicatorAndButtons()
            scrollToContinuousPage(target)
            ensureContinuousWindow(target)
            return
        }
        if (target == currentPage && pageView.hasBitmap()) {
            // En primera/última página la vista pudo quedar fuera de pantalla
            // tras la salida animada: descartar la entrada pendiente y volver.
            pageView.clearPendingEnter()
            pageView.resetPosition()
            updatePageIndicatorAndButtons()
            return
        }
        currentPage = target
        // El documento en pantalla es el último abierto: su página es la guardada.
        prefs.lastPage = currentPage
        updatePageIndicatorAndButtons()
        // Nueva página: zoom de vuelta al ajuste del modo actual (zoom 1).
        requestCurrentPage(resetZoom = true, applyZoomAfter = null)
    }

    /**
     * Saltador de páginas: diálogo con un EditText numérico pre-rellenado.
     * Al confirmar acota a 1..pageCount, ignora texto inválido/vacío y cierra
     * el teclado. Enter/IME_ACTION_DONE también confirma.
     */
    private fun showGoToPageDialog() {
        if (epubBook != null) {
            showEpubTocDialog()
            return
        }
        if (state != State.READING || controller.pageCount <= 0) return

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            gravity = Gravity.CENTER_HORIZONTAL
            hint = getString(R.string.go_to_page_hint, controller.pageCount)
            setSingleLine(true)
            setText((currentPage + 1).toString())
            // Fondo y padding propios del campo dentro del diálogo.
            setBackgroundResource(R.drawable.bg_input)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            // Página actual preseleccionada: teclear sustituye, no concatena.
            selectAll()
        }

        // Margen alrededor del campo: el diálogo no lo aporta por sí solo.
        val container = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(4))
            addView(input)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.go_to_page)
            .setView(container)
            .setPositiveButton(R.string.go_to_page_confirm) { _, _ ->
                confirmGoToPage(input)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        // Enter o botón "hecho" del teclado = confirmar.
        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO || isEnter
            ) {
                confirmGoToPage(input)
                dialog.dismiss()
                true
            } else {
                false
            }
        }

        dialog.show()
        // Foco al campo y teclado visible (el diálogo ya tiene ventana puesta).
        input.requestFocus()
        input.selectAll()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    /** Parsea y aplica el número del saltador; ignora lo inválido sin crash. */
    private fun confirmGoToPage(input: EditText) {
        hideKeyboard(input)
        val page = input.text?.toString()?.trim()?.toIntOrNull() ?: return
        if (controller.pageCount <= 0) return
        val bounded = page.coerceIn(1, controller.pageCount)
        goToPage(bounded - 1)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    /**
     * Pide el render de la página actual al ancho de la vista (acotado).
     * - [resetZoom] true: la página nueva entra a zoom 1 (o a [applyZoomAfter]
     *   si se está restaurando el zoom guardado).
     * - [resetZoom] false: se conserva el zoom relativo (re-render por rotación).
     */
    private fun requestCurrentPage(resetZoom: Boolean, applyZoomAfter: Float?) {
        if (state != State.READING || !controller.isOpen) return

        val targetWidth = computeTargetWidthPx()
        lastTargetWidthPx = targetWidth

        controller.requestPage(currentPage, targetWidth) { bitmap ->
            // El controlador solo invoca esto en el hilo principal y solo si
            // la petición sigue vigente (generación).
            if (bitmap == null) {
                // La página vieja pudo quedarse fuera de pantalla tras la
                // salida animada: que vuelva antes de seguir mostrándola.
                pageView.clearPendingEnter()
                pageView.resetPosition()
                // Fallo de render: no crashear. Si ya había una página en
                // pantalla se conserva; si no, se avisa sobre el fondo oscuro.
                if (!pageView.hasBitmap()) {
                    renderErrorText.visibility = View.VISIBLE
                } else {
                    renderErrorText.visibility = View.VISIBLE
                }
                return@requestPage
            }
            renderErrorText.visibility = View.GONE
            pageView.setBitmap(bitmap, resetZoom)
            if (applyZoomAfter != null) {
                pageView.setZoom(applyZoomAfter)
            }
            updatePageIndicatorAndButtons()
            // Precarga de las páginas vecinas para que el siguiente swipe sea
            // inmediato; el controlador ignora las que ya estén en caché.
            controller.prefetchAdjacent(currentPage, targetWidth)
        }
    }

    private fun updatePageIndicatorAndButtons() {
        // En pantallas estrechas (móviles) el texto largo se parte en dos
        // líneas y se recorta: se usa un formato compacto y letra menor.
        val narrow = resources.displayMetrics.widthPixels /
            resources.displayMetrics.density < NARROW_BAR_WIDTH_DP
        pageIndicator.textSize = if (narrow) 12f else 14f
        val book = epubBook
        if (book != null) {
            val count = book.chapters.size
            pageIndicator.text = when {
                count <= 0 -> getString(R.string.page_placeholder)
                narrow -> getString(R.string.chapter_of_compact, epubChapterIndex + 1, count)
                else -> getString(R.string.chapter_of, epubChapterIndex + 1, count)
            }
            previousButton.isEnabled = epubChapterIndex > 0
            nextButton.isEnabled = epubChapterIndex < count - 1
            return
        }
        if (controller.pageCount > 0) {
            // Con ▾: el indicador es pulsable (saltador de páginas).
            pageIndicator.text = getString(
                if (narrow) R.string.go_to_page_compact else R.string.go_to_page_short,
                currentPage + 1,
                controller.pageCount
            )
        } else {
            pageIndicator.text = getString(R.string.go_to_page_placeholder)
        }
        previousButton.isEnabled = currentPage > 0
        nextButton.isEnabled = currentPage < controller.pageCount - 1
    }

    /** Cierra el documento y vuelve a la biblioteca (sin salir de la app). */
    private fun closeDocument() {
        saveReadingPosition()
        // Limpiar la vista antes de que el controlador recicle los bitmaps.
        pageView.setBitmap(null, true)
        controller.close()
        currentPage = 0
        currentDocumentName = ""
        // EPUB: soltar el WebView y borrar la copia extraída.
        if (::epubWebView.isInitialized) {
            epubWebView.loadUrl("about:blank")
        }
        EpubDocument.close(epubBook)
        epubBook = null
        epubChapterIndex = 0
        // La biblioteca vuelve a rotar libre (sin orientación forzada).
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        lastTargetWidthPx = 0
        // Al volver a EMPTY se restablecen los controles visibles.
        controlsVisible = true
        renderErrorText.visibility = View.GONE
        setState(State.EMPTY)
        // Reescanear en fondo al volver: refleja cambios hechos en disco.
        rebuildLibraryItems()
        refreshLibrary()
    }

    // ------------------------------------------------------------------
    // Biblioteca: escaneo de carpetas, lista y acciones
    // ------------------------------------------------------------------

    /**
     * Reescanea las carpetas guardadas en segundo plano (nunca en main).
     * Un contador de generación descarta resultados obsoletos: si se pide un
     * escaneo nuevo antes de que termine el anterior, manda el último.
     */
    private fun refreshLibrary() {
        if (!::libraryExecutor.isInitialized || libraryExecutor.isShutdown) return
        val generation = scanGeneration.incrementAndGet()
        val folders = prefs.libraryFolders
        // Reflejar recientes ya (sin esperar al escaneo) y avisar de la búsqueda.
        rebuildLibraryItems()
        libraryScanningLayout.visibility = View.VISIBLE
        updateLibraryEmptyVisibility(scanning = true)

        val scanner = LibraryScanner(
            applicationContext.contentResolver,
            getString(R.string.library_folder_fallback)
        )
        try {
            libraryExecutor.execute {
                val outcome = try {
                    scanner.scan(folders)
                } catch (e: Exception) {
                    ScanOutcome(emptyList(), emptyMap(), folders.toSet())
                }
                mainHandler.post {
                    if (isDestroyed || generation != scanGeneration.get()) return@post
                    libraryScannedPdfs = outcome.pdfs
                    libraryFolderNames = outcome.folderNames
                    libraryInaccessibleFolders = outcome.inaccessibleFolderUris
                    libraryScanningLayout.visibility = View.GONE
                    rebuildLibraryItems()
                    updateLibraryEmptyVisibility(scanning = false)
                }
            }
        } catch (e: RejectedExecutionException) {
            libraryScanningLayout.visibility = View.GONE
            updateLibraryEmptyVisibility(scanning = false)
        }
    }

    /**
     * Construye los items lógicos y las filas de presentación: sección
     * "Favoritos" primero (sin repetirlos en Recientes), sección "Recientes"
     * (hasta 8, con carpeta de origen si se conoce) excluyendo los favoritos
     * y sección "Carpetas" con los PDFs escaneados ordenados por nombre. Una
     * URI de recientes no se repite en Carpetas. Después se derivan
     * [libraryRows]: en LIST cada item es una fila y en CARDS los PDFs
     * consecutivos de cada sección se agrupan en filas Grid.
     */
    private fun rebuildLibraryItems() {
        libraryItems.clear()

        val favorites = prefs.favoritePdfs
        val favUris = favorites.map { it.uri }.toSet()
        val recents = prefs.recentPdfs
        val recentUris = recents.map { it.uri }.toSet()
        val scannedByUri = libraryScannedPdfs.associateBy { it.uri }

        if (favorites.isNotEmpty()) {
            libraryItems.add(
                LibraryItem(
                    LibraryRowType.HEADER,
                    getString(R.string.library_favorites_section)
                )
            )
            for (fav in favorites) {
                val origin = scannedByUri[fav.uri]?.folderName
                    ?: getString(R.string.library_favorite_origin)
                libraryItems.add(
                    LibraryItem(
                        type = LibraryRowType.PDF,
                        title = fav.name,
                        subtitle = origin,
                        uri = fav.uri,
                        folderUri = null,
                        isRecent = false,
                        isFavorite = true
                    )
                )
            }
        }

        val visibleRecents = recents.filter { it.uri !in favUris }
        if (visibleRecents.isNotEmpty()) {
            libraryItems.add(
                LibraryItem(LibraryRowType.HEADER, getString(R.string.library_recent_section))
            )
            for (recent in visibleRecents) {
                val origin = scannedByUri[recent.uri]?.folderName
                    ?: getString(R.string.library_recent_origin)
                libraryItems.add(
                    LibraryItem(
                        type = LibraryRowType.PDF,
                        title = recent.name,
                        subtitle = origin,
                        uri = recent.uri,
                        folderUri = null,
                        isRecent = true,
                        isFavorite = favUris.contains(recent.uri)
                    )
                )
            }
        }

        val folderPdfs = libraryScannedPdfs.filter { it.uri !in recentUris }
        if (folderPdfs.isNotEmpty()) {
            libraryItems.add(
                LibraryItem(LibraryRowType.HEADER, getString(R.string.library_folders_section))
            )
            for (pdf in folderPdfs) {
                libraryItems.add(
                    LibraryItem(
                        type = LibraryRowType.PDF,
                        title = pdf.name,
                        subtitle = pdf.folderName,
                        uri = pdf.uri,
                        folderUri = pdf.folderUri,
                        isRecent = false,
                        isFavorite = favUris.contains(pdf.uri)
                    )
                )
            }
        }

        libraryRows.clear()
        if (prefs.libraryViewMode == Prefs.VIEW_MODE_CARDS) {
            val columns = libraryGridColumns()
            val pending = mutableListOf<LibraryItem>()
            fun flushPending() {
                if (pending.isEmpty()) return
                for (chunk in pending.chunked(columns)) {
                    val cells = chunk.toMutableList<LibraryItem?>()
                    while (cells.size < columns) {
                        cells.add(null)
                    }
                    libraryRows.add(LibraryRow.Grid(cells))
                }
                pending.clear()
            }
            for (item in libraryItems) {
                if (item.type == LibraryRowType.HEADER) {
                    flushPending()
                    libraryRows.add(LibraryRow.Header(item.title))
                } else {
                    pending.add(item)
                }
            }
            flushPending()
        } else {
            for (item in libraryItems) {
                if (item.type == LibraryRowType.HEADER) {
                    libraryRows.add(LibraryRow.Header(item.title))
                } else {
                    libraryRows.add(LibraryRow.Pdf(item))
                }
            }
        }

        if (::libraryAdapter.isInitialized) {
            libraryAdapter.notifyDataSetChanged()
        }
        updateLibraryEmptyVisibility(
            scanning = libraryScanningLayout.visibility == View.VISIBLE
        )
    }

    // Columnas de la cuadrícula según el ancho útil en dp: una tarjeta cada
    // ~180dp, entre 2 y 5 (5 en 1024dp, 3 en 600dp).
    private fun libraryGridColumns(): Int {
        val widthDp = resources.displayMetrics.widthPixels /
            resources.displayMetrics.density
        return (widthDp / 180).toInt().coerceIn(2, 5)
    }

    /**
     * Pide la miniatura de portada de un PDF (sin bloquear la UI: el
     * controlador renderiza en su único hilo y avisa en el principal). Una
     * sola petición por URI mientras está en vuelo; si ya está en caché o
     * en vuelo no se pide nada. Si llega con la actividad destruida, el
     * bitmap se recicla sin cachear.
     */
    private fun requestThumbnail(uri: String) {
        // EPUB: el WebView no da una portada barata; se deja el marcador.
        if (isEpubName(uri)) return
        if (thumbCache.get(uri) != null || uri in thumbInFlight) return
        thumbInFlight.add(uri)
        // La miniatura sale de la fuente que corresponda al tipo de archivo
        // (cada una tiene su propio hilo; en la biblioteca no hay documento
        // abierto, así que nunca compiten).
        val source = if (isComicName(uri)) comicController else pdfController
        source.requestThumbnail(Uri.parse(uri), THUMBNAIL_TARGET_WIDTH_PX) { bitmap ->
            thumbInFlight.remove(uri)
            if (bitmap == null) return@requestThumbnail
            if (isDestroyed) {
                bitmap.recycle()
                return@requestThumbnail
            }
            thumbCache.put(uri, bitmap)
            bindLoadedThumbnail(uri, bitmap)
        }
    }

    /**
     * Aplica una miniatura recién cargada a las celdas enlazadas que siguen
     * mostrando ese URI (las filas se reciclan: el tag R.id.libraryCardThumb
     * de cada ImageView dice qué URI muestra ahora). Las referencias débiles
     * muertas se retiran durante el recorrido.
     */
    private fun bindLoadedThumbnail(uri: String, bitmap: Bitmap) {
        val iterator = boundThumbViews.iterator()
        while (iterator.hasNext()) {
            val thumb = iterator.next().get()
            if (thumb == null) {
                iterator.remove()
                continue
            }
            if (thumb.getTag(R.id.libraryCardThumb) == uri && !bitmap.isRecycled) {
                thumb.setImageBitmap(bitmap)
                (thumb.parent as? View)?.findViewById<View>(
                    R.id.libraryCardPlaceholder
                )?.visibility = View.GONE
            }
        }
    }

    private fun updateLibraryEmptyVisibility(scanning: Boolean) {
        if (!::libraryEmptyLayout.isInitialized) return
        val showEmpty = libraryItems.isEmpty() && !scanning
        libraryEmptyLayout.visibility = if (showEmpty) View.VISIBLE else View.GONE
        if (showEmpty) {
            // Si hay carpetas guardadas pero ninguna dio PDFs accesibles, avisar.
            libraryEmptyText.text = if (
                prefs.libraryFolders.isNotEmpty() && libraryInaccessibleFolders.isNotEmpty()
            ) {
                getString(R.string.library_no_access)
            } else {
                getString(R.string.library_empty)
            }
        }
    }

    /**
     * Ajustes: modo de presentación de la biblioteca (lista o tarjetas).
     * Sin mensaje: en API 23 un setMessage taparía las opciones. Al aceptar,
     * solo si cambia el modo se guarda y se reconstruyen las filas.
     */
    /** Acciones del botón flotante de la biblioteca: carpeta o archivo. */
    private fun showAddDocumentOptions() {
        showOptionsDialog(
            getString(R.string.library_add_actions),
            listOf(
                MenuOption(getString(R.string.library_add_folder), R.drawable.ic_folder_open) {
                    launchFolderPicker()
                },
                MenuOption(getString(R.string.library_open_file), R.drawable.ic_pdf) {
                    launchPdfPicker()
                }
            )
        )
    }

    /**
     * Ajustes de la biblioteca: menú con el modo de vista y la búsqueda de
     * actualizaciones (el repositorio oficial es público, sin token).
     */
    private fun showSettingsDialog() {
        val cards = prefs.libraryViewMode == Prefs.VIEW_MODE_CARDS
        showOptionsDialog(
            getString(R.string.settings_title),
            listOf(
                MenuOption(
                    getString(
                        R.string.settings_view_mode_row,
                        getString(
                            if (cards) {
                                R.string.settings_view_mode_cards
                            } else {
                                R.string.settings_view_mode_list
                            }
                        )
                    ),
                    if (cards) R.drawable.ic_view_continuous else R.drawable.ic_view_page
                ) { showViewModeDialog() },
                MenuOption(
                    getString(
                        R.string.settings_theme_row,
                        getString(
                            if (prefs.themeMode == Prefs.THEME_LIGHT) {
                                R.string.settings_theme_light
                            } else {
                                R.string.settings_theme_dark
                            }
                        )
                    ),
                    R.drawable.ic_theme
                ) { showThemeDialog() },
                MenuOption(
                    getString(R.string.settings_accent_row, accentLabel(prefs.accentColor)),
                    R.drawable.ic_palette
                ) { showAccentDialog() },
                MenuOption(getString(R.string.check_updates), R.drawable.ic_update) {
                    checkForUpdates(manual = true)
                }
            )
        )
    }

    /** Submenú de modo de vista: lista o tarjetas con miniaturas. */
    private fun showViewModeDialog() {
        var selected = if (prefs.libraryViewMode == Prefs.VIEW_MODE_CARDS) 1 else 0
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setSingleChoiceItems(
                arrayOf(
                    getString(R.string.settings_view_mode_list),
                    getString(R.string.settings_view_mode_cards)
                ),
                selected
            ) { _, which ->
                selected = which
            }
            .setPositiveButton(R.string.settings_accept) { _, _ ->
                val newMode = if (selected == 1) {
                    Prefs.VIEW_MODE_CARDS
                } else {
                    Prefs.VIEW_MODE_LIST
                }
                if (newMode != prefs.libraryViewMode) {
                    prefs.libraryViewMode = newMode
                    rebuildLibraryItems()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------
    // Actualización desde GitHub (repositorio oficial público)
    // ------------------------------------------------------------------

    /**
     * Consulta la última release del repositorio en un hilo de fondo y, si
     * hay versión nueva con APK, ofrece actualizar. Los errores de red
     * nunca crashean: solo se avisa (si la búsqueda la pidió el usuario).
     */
    private fun checkForUpdates(manual: Boolean) {
        if (manual) {
            Toast.makeText(this, R.string.checking_updates, Toast.LENGTH_SHORT).show()
        }
        try {
            libraryExecutor.execute {
                var failure = false
                var tag: String? = null
                var apkUrl: String? = null
                try {
                    val connection = URL(UPDATE_API_URL).openConnection() as HttpURLConnection
                    connection.connectTimeout = UPDATE_TIMEOUT_MS
                    connection.readTimeout = UPDATE_TIMEOUT_MS
                    connection.setRequestProperty("User-Agent", "PDFast")
                    connection.setRequestProperty("Accept", "application/vnd.github+json")
                    try {
                        connection.inputStream.use { input ->
                            val json = JSONObject(input.bufferedReader().readText())
                            tag = json.optString("tag_name").trim().ifEmpty { null }
                            val assets = json.optJSONArray("assets")
                            if (assets != null) {
                                for (i in 0 until assets.length()) {
                                    val asset = assets.optJSONObject(i) ?: continue
                                    val name = asset.optString("name")
                                    if (name.lowercase(java.util.Locale.ROOT).endsWith(".apk")) {
                                        apkUrl = asset.optString("browser_download_url")
                                        break
                                    }
                                }
                            }
                        }
                    } finally {
                        connection.disconnect()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "No se pudo consultar la última release", e)
                    failure = true
                }
                val latestTag = tag
                val downloadUrl = apkUrl
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    when {
                        failure || latestTag == null -> if (manual) {
                            Toast.makeText(
                                this, R.string.update_error, Toast.LENGTH_SHORT
                            ).show()
                        }
                        downloadUrl.isNullOrEmpty() -> if (manual) {
                            Toast.makeText(
                                this, R.string.update_no_apk, Toast.LENGTH_SHORT
                            ).show()
                        }
                        isNewerVersion(latestTag) -> showUpdateDialog(latestTag, downloadUrl)
                        manual -> Toast.makeText(
                            this, R.string.update_up_to_date, Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // Actividad cerrándose: nada que hacer.
        }
    }

    /** Versión instalada (versionName del manifiesto). */
    private fun installedVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }

    /** Compara la etiqueta remota (v1.2) con la versión instalada (1.1.x). */
    private fun isNewerVersion(tag: String): Boolean {
        fun parts(value: String): List<Int> = value.trim()
            .removePrefix("v").removePrefix("V")
            .split('.')
            .map { segment -> segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val remote = parts(tag)
        val local = parts(installedVersionName())
        for (i in 0 until maxOf(remote.size, local.size)) {
            val r = remote.getOrElse(i) { 0 }
            val l = local.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        return false
    }

    private fun showUpdateDialog(tag: String, apkUrl: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.update_available_title)
            .setMessage(
                getString(R.string.update_available_message, tag, installedVersionName())
            )
            .setPositiveButton(R.string.update_now) { _, _ -> downloadUpdate(apkUrl) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Descarga el APK de la release con barra de progreso y lo entrega al
     * instalador. Todo el trabajo de red va en el hilo de fondo de la
     * biblioteca; la UI solo recibe progreso por el handler principal.
     */
    private fun downloadUpdate(apkUrl: String) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val label = TextView(this).apply { text = getString(R.string.update_downloading) }
        val progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
        }
        container.addView(label)
        container.addView(progress)
        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        try {
            libraryExecutor.execute {
                var error = false
                val dir = File(cacheDir, "update").apply { mkdirs() }
                val target = File(dir, "PDFast.apk")
                try {
                    val connection = URL(apkUrl).openConnection() as HttpURLConnection
                    connection.connectTimeout = UPDATE_TIMEOUT_MS
                    connection.readTimeout = UPDATE_TIMEOUT_MS
                    connection.setRequestProperty("User-Agent", "PDFast")
                    // El CDN de descargas usa una cadena Let's Encrypt cuya
                    // raíz no está en Android 6: añadirla para el handshake.
                    if (connection is HttpsURLConnection) {
                        updateSslContext()?.let { context ->
                            connection.sslSocketFactory = context.socketFactory
                        }
                    }
                    try {
                        val total = connection.contentLength
                        var downloaded = 0
                        var lastPercent = -1
                        val buffer = ByteArray(64 * 1024)
                        connection.inputStream.use { input ->
                            FileOutputStream(target).use { out ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    out.write(buffer, 0, read)
                                    downloaded += read
                                    if (total > 0) {
                                        val percent = (downloaded * 100L / total).toInt()
                                        if (percent != lastPercent) {
                                            lastPercent = percent
                                            mainHandler.post { progress.progress = percent }
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        connection.disconnect()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "No se pudo descargar la actualización", e)
                    error = true
                }
                mainHandler.post {
                    dialog.dismiss()
                    if (isFinishing || isDestroyed) return@post
                    if (error) {
                        Toast.makeText(
                            this, R.string.update_error, Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        installUpdate(target)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            dialog.dismiss()
        }
    }

    /**
     * Contexto TLS para la descarga: CAs del sistema más la raíz ISRG X1
     * empaquetada (Android 6 no la incluye y el CDN de GitHub la usa).
     * Null si no se puede construir: se usará el TLS por defecto.
     */
    private fun updateSslContext(): SSLContext? {
        return try {
            val systemFactory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm()
            )
            systemFactory.init(null as KeyStore?)
            val system = systemFactory.trustManagers
                .filterIsInstance<X509TrustManager>().firstOrNull() ?: return null

            val certificate = resources.openRawResource(R.raw.isrg_root_x1).use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
            val extraStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("isrg-root-x1", certificate)
            }
            val extraFactory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm()
            ).apply { init(extraStore) }
            val extra = extraFactory.trustManagers
                .filterIsInstance<X509TrustManager>().firstOrNull() ?: return null

            val combined = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    system.checkClientTrusted(chain, authType)
                }

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try {
                        system.checkServerTrusted(chain, authType)
                    } catch (e: CertificateException) {
                        extra.checkServerTrusted(chain, authType)
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    system.acceptedIssuers + extra.acceptedIssuers
            }
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(combined), null) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Valida el APK descargado (mismo paquete y misma firma que la app
     * instalada) y abre el instalador del sistema.
     */
    private fun installUpdate(file: File) {
        val archiveInfo = packageManager.getPackageArchiveInfo(
            file.absolutePath, PackageManager.GET_SIGNATURES
        )
        val installedInfo = try {
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        } catch (e: Exception) {
            null
        }
        val samePackage = archiveInfo?.packageName == packageName
        val sameSignature = archiveInfo?.signatures?.firstOrNull()?.toCharsString() ==
            installedInfo?.signatures?.firstOrNull()?.toCharsString()
        if (!samePackage || !sameSignature) {
            Toast.makeText(this, R.string.update_invalid_apk, Toast.LENGTH_SHORT).show()
            return
        }
        // Android 6 solo instala desde file://, y el instalador (otra app)
        // no puede leer la caché privada: se copia a la caché externa, que
        // sí es legible con su permiso de almacenamiento. Desde Android 7
        // está prohibido file:// y se usa el proveedor propio por content://.
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Uri.parse("content://$packageName.apkprovider/PDFast.apk")
        } else {
            val externalDir = File(externalCacheDir ?: cacheDir, "update").apply { mkdirs() }
            val externalFile = File(externalDir, "PDFast.apk")
            file.copyTo(externalFile, overwrite = true)
            Uri.fromFile(externalFile)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, ApkFileProvider.MIME_APK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.update_install_error, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Tocar una fila de la lista: solo las filas Pdf abren (las Grid de
     * tarjetas llaman directamente a [openLibraryItem] desde cada celda).
     */
    /** Abrir un PDF de la biblioteca; si sigue siendo el último, restaurar página/zoom. */
    private fun openLibraryItem(item: LibraryItem) {
        val uriString = item.uri ?: return
        val uri = try {
            Uri.parse(uriString)
        } catch (e: Exception) {
            return
        }
        val isLast = uriString == prefs.lastUri
        openDocument(
            uri = uri,
            restorePage = if (isLast) prefs.lastPage else 0,
            restoreZoom = if (isLast) prefs.lastZoom else Prefs.DEFAULT_ZOOM,
            isAutomaticReopen = false,
            displayName = item.title
        )
    }

    /**
     * Pulsación larga sobre un PDF (lista o tarjeta de la cuadrícula): menú
     * de acciones con compartir, favorito, quitar de recientes/carpeta y
     * eliminar del almacenamiento.
     */
    private fun onLibraryPdfLongClick(item: LibraryItem): Boolean {
        val uri = item.uri ?: return false
        val options = mutableListOf<MenuOption>()
        options.add(
            MenuOption(getString(R.string.share_file), R.drawable.ic_share) {
                shareDocument(uri, item.title)
            }
        )
        options.add(
            MenuOption(
                getString(
                    if (item.isFavorite) R.string.favorite_remove else R.string.favorite_add
                ),
                if (item.isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            ) {
                toggleFavorite(uri, item.title)
            }
        )
        if (item.isRecent) {
            options.add(
                MenuOption(
                    getString(R.string.library_remove_recent_action),
                    R.drawable.ic_close
                ) {
                    showRemoveRecentDialog(item)
                }
            )
        }
        if (item.folderUri != null) {
            options.add(
                MenuOption(
                    getString(R.string.library_remove_folder_action),
                    R.drawable.ic_library
                ) {
                    showRemoveFolderDialog(item)
                }
            )
        }
        options.add(
            MenuOption(getString(R.string.delete_file), R.drawable.ic_delete, danger = true) {
                confirmDeleteDocument(item)
            }
        )
        showOptionsDialog(getString(R.string.library_actions_title), options)
        return true
    }

    /** Una acción de los menús de opciones (lector o biblioteca). */
    private data class MenuOption(
        val label: String,
        val iconRes: Int,
        val danger: Boolean = false,
        val action: () -> Unit
    )

    /**
     * Menú del lector: agrupa favorito, orientación, eje de deslizamiento,
     * compartir y volver a la biblioteca. Se calcula al abrirlo, así que
     * refleja siempre el estado actual del documento.
     */
    private fun showReaderOptionsDialog() {
        if (state != State.READING) return
        val uri = prefs.lastUri ?: return
        val name = currentDocumentName.ifBlank {
            queryDisplayName(Uri.parse(uri)) ?: uri
        }
        val isFav = prefs.isFavorite(uri)
        if (epubBook != null) {
            // En EPUB no hay página ni eje de deslizamiento: índice, orientación,
            // favorito, compartir y volver.
            showOptionsDialog(
                getString(R.string.reader_options),
                listOf(
                    MenuOption(
                        getString(if (isFav) R.string.favorite_remove else R.string.favorite_add),
                        if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
                    ) { toggleFavorite(uri, name) },
                    MenuOption(getString(R.string.epub_toc), R.drawable.ic_toc) {
                        showEpubTocDialog()
                    },
                    MenuOption(
                        getString(R.string.orientation_change),
                        R.drawable.ic_screen_rotation
                    ) { toggleReadingOrientation() },
                    MenuOption(getString(R.string.share_file), R.drawable.ic_share) {
                        shareDocument(uri, name)
                    }
                )
            )
            return
        }
        val vertical = prefs.swipeOrientationFor(uri) == Prefs.SWIPE_VERTICAL
        val options = listOf(
            MenuOption(
                getString(if (isFav) R.string.favorite_remove else R.string.favorite_add),
                if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            ) { toggleFavorite(uri, name) },
            MenuOption(getString(R.string.orientation_change), R.drawable.ic_screen_rotation) {
                toggleReadingOrientation()
            },
            MenuOption(
                getString(
                    if (vertical) R.string.swipe_direction_vertical
                    else R.string.swipe_direction_horizontal
                ),
                if (vertical) R.drawable.ic_swipe_vertical else R.drawable.ic_swipe_horizontal
            ) { toggleSwipeDirectionForCurrentDocument() },
            MenuOption(
                getString(R.string.view_mode_menu) + ": " + getString(
                    if (isContinuousMode()) {
                        R.string.view_mode_page
                    } else {
                        R.string.view_mode_continuous
                    }
                ),
                if (isContinuousMode()) {
                    R.drawable.ic_view_page
                } else {
                    R.drawable.ic_view_continuous
                }
            ) { toggleReadingViewMode() },
            MenuOption(
                getString(
                    R.string.fit_mode_row,
                    getString(
                        when (pageView.getFitMode()) {
                            PdfPageView.FitMode.WIDTH -> R.string.fit_mode_width
                            PdfPageView.FitMode.PAGE -> R.string.fit_mode_page
                            PdfPageView.FitMode.HEIGHT -> R.string.fit_mode_height
                        }
                    )
                ),
                R.drawable.ic_view_page
            ) { showFitModeDialog() },
            MenuOption(getString(R.string.share_file), R.drawable.ic_share) {
                shareDocument(uri, name)
            }
        )
        showOptionsDialog(getString(R.string.reader_options), options)
    }

    /** Diálogo de acciones con filas icono + texto (sin RecyclerView). */
    private fun showOptionsDialog(title: String, options: List<MenuOption>) {
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = options.size

            override fun getItem(position: Int): Any = options[position]

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: LayoutInflater.from(this@MainActivity)
                    .inflate(R.layout.item_menu_option, parent, false)
                val option = options[position]
                val icon = view.findViewById<ImageView>(R.id.menuOptionIcon)
                icon.setImageResource(option.iconRes)
                icon.imageTintList = ColorStateList.valueOf(
                    themeColor(
                        if (option.danger) R.attr.pdfDanger else R.attr.pdfTextSecondary
                    )
                )
                val text = view.findViewById<TextView>(R.id.menuOptionText)
                text.text = option.label
                if (option.danger) {
                    text.setTextColor(themeColor(R.attr.pdfDanger))
                }
                return view
            }
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setAdapter(adapter) { _, which -> options[which].action() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Comparte el documento con otra app: ACTION_SEND con la URI y permiso
     * de lectura temporal para el destino (no hace falta INTERNET ni
     * permisos de almacenamiento).
     */
    // ------------------------------------------------------------------
    // Modo continuo (scroll vertical con carga bajo demanda)
    // ------------------------------------------------------------------

    private fun isContinuousMode(): Boolean =
        prefs.readingViewMode == Prefs.READING_MODE_CONTINUOUS

    /**
     * Muestra el lector EPUB (WebView), la página única o la tira continua
     * según el documento, el modo y el estado.
     */
    private fun applyReadingViewMode() {
        if (!::continuousScroll.isInitialized) return
        val epub = epubBook != null && state == State.READING
        if (::epubWebView.isInitialized) {
            epubWebView.visibility = if (epub) View.VISIBLE else View.GONE
        }
        val continuous = isContinuousMode() && state == State.READING && !epub
        continuousHScroll.visibility = if (continuous) View.VISIBLE else View.GONE
        pageView.visibility = if (continuous || epub) View.GONE else View.VISIBLE
        if (!continuous) {
            resetContinuousZoomState()
            continuousPages.removeAllViews()
            continuousViews.clear()
            continuousPending.clear()
            continuousStale.clear()
            continuousInFlight = -1
            continuousZoom = 1f
        }
    }

    /**
     * Construye una ImageView por página con altura provisional; al cargar
     * cada página se ajusta su alto al aspecto real (se recuerda para no
     * saltar al recargar). Mantiene la página actual en pantalla.
     */
    private fun buildContinuousPages() {
        resetContinuousZoomState()
        continuousPages.removeAllViews()
        continuousViews.clear()
        continuousPending.clear()
        continuousStale.clear()
        continuousInFlight = -1
        val count = controller.pageCount
        continuousAspects = FloatArray(count)
        if (count <= 0) return
        // El ancho de la tira ocupa la pantalla (por el zoom), sin el tope de
        // render: el bitmap sí se acota, pero la página se escala al ancho real.
        val width = continuousStripWidth()
        continuousContentWidth = width
        val provisionalHeight = (width * DEFAULT_PAGE_ASPECT).toInt().coerceAtLeast(1)
        for (i in 0 until count) {
            val image = ImageView(this)
            image.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                provisionalHeight
            ).apply { bottomMargin = (4 * resources.displayMetrics.density).toInt() }
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            image.setBackgroundColor(themeColor(R.attr.pdfBackgroundDeep))
            image.contentDescription = getString(R.string.page_of, i + 1, count)
            image.setOnClickListener { toggleControlsVisibility() }
            continuousPages.addView(image)
            continuousViews.add(image)
        }
        continuousScroll.layoutParams = continuousScroll.layoutParams.apply {
            this.width = width
        }
        continuousPages.layoutParams = continuousPages.layoutParams.apply {
            this.width = width
        }
        applyContinuousStripGravity(width)
        continuousScroll.scrollTo(0, 0)
        continuousScroll.post {
            if (!isContinuousMode() || state != State.READING) return@post
            scrollToContinuousPage(currentPage)
            ensureContinuousWindow(currentPage)
        }
    }

    private fun scrollToContinuousPage(index: Int) {
        val child = continuousViews.getOrNull(index) ?: return
        continuousScroll.scrollTo(0, child.top)
    }

    /** Sigue la página visible al hacer scroll y mantiene cargada la ventana. */
    private fun onContinuousScroll(scrollY: Int) {
        if (state != State.READING || !isContinuousMode()) return
        // Durante el pinch/consolidación la tira se reescala y se recoloca:
        // el scroll que dispara el layout no debe cambiar la página actual ni
        // pedir renders (temblor).
        if (continuousScaleDetector.isInProgress || continuousLayoutLocked) return
        var firstVisible = 0
        for (i in continuousViews.indices) {
            if (continuousViews[i].bottom >= scrollY) {
                firstVisible = i
                break
            }
        }
        if (firstVisible != currentPage) {
            currentPage = firstVisible
            prefs.lastPage = currentPage
            updatePageIndicatorAndButtons()
        }
        ensureContinuousWindow(firstVisible)
    }

    /**
     * Ventana de ±2 páginas alrededor del centro: descarga las de fuera y
     * encola las de dentro de la más cercana al centro hacia fuera.
     */
    private fun ensureContinuousWindow(center: Int) {
        if (continuousViews.isEmpty()) return
        val lo = (center - CONTINUOUS_WINDOW).coerceAtLeast(0)
        val hi = (center + CONTINUOUS_WINDOW).coerceAtMost(continuousViews.size - 1)
        for (i in continuousViews.indices) {
            if (i < lo || i > hi) {
                val image = continuousViews[i]
                if (image.drawable != null) image.setImageDrawable(null)
            }
        }
        for (i in (lo..hi).sortedBy { Math.abs(it - center) }) {
            val image = continuousViews[i]
            val needsRender = image.drawable == null || i in continuousStale
            if (needsRender && i != continuousInFlight && i !in continuousPending) {
                continuousPending.add(i)
            }
        }
        requestNextContinuousPage()
    }

    /**
     * Pide UNA página cada vez: el controlador invalida la petición anterior
     * con cada requestPage, así que no se puede tener más de una en vuelo.
     */
    private fun requestNextContinuousPage() {
        if (continuousInFlight >= 0) return
        // Durante el pinch/consolidación no se piden renders: sus alturas
        // cambiarían la tira bajo el dedo. Al soltar, rerenderContinuousWindow
        // los relanza y finishContinuousZoomConsolidation reanuda la cola.
        if (continuousScaleDetector.isInProgress || continuousLayoutLocked) return
        while (continuousPending.isNotEmpty()) {
            val index = continuousPending.removeFirst()
            if (!controller.isOpen || index < 0 || index >= controller.pageCount) continue
            val image = continuousViews.getOrNull(index)
            if (image?.drawable != null && index !in continuousStale) continue
            continuousInFlight = index
            controller.requestPage(index, continuousRenderWidth()) { bitmap ->
                continuousInFlight = -1
                if (state == State.READING && isContinuousMode()) {
                    if (bitmap != null) applyContinuousBitmap(index, bitmap)
                    requestNextContinuousPage()
                }
            }
            return
        }
    }

    private fun applyContinuousBitmap(index: Int, bitmap: Bitmap) {
        val image = continuousViews.getOrNull(index) ?: return
        if (bitmap.isRecycled) return
        continuousStale.remove(index)
        image.setImageBitmap(bitmap)
        val aspect = bitmap.height.toFloat() / bitmap.width.toFloat()
        continuousAspects[index] = aspect
        // Durante el pinch/consolidación no se toca el alto: cambiaría el
        // contenido bajo el dedo (choques con la página vecina). Al soltar se
        // normalizan las alturas al aspecto conocido.
        if (continuousScaleDetector.isInProgress || continuousLayoutLocked) return
        val params = image.layoutParams
        val oldHeight = params.height
        val newHeight = (continuousContentWidth * aspect).toInt().coerceAtLeast(1)
        if (Math.abs(newHeight - oldHeight) < 2) return
        // Si la página medida queda por encima del viewport actual, su cambio
        // de alto desplaza todo lo visible: compensar el scroll en el próximo
        // layout (sin saltos y con la geometría nueva ya aplicada).
        val aboveViewport = image.top < continuousScroll.scrollY
        params.height = newHeight
        image.layoutParams = params
        if (aboveViewport) {
            pendingContinuousScrollDeltaY += newHeight - oldHeight
        }
    }

    /** Quita la transformación temporal del pinch en vivo. */
    private fun resetContinuousLiveTransform() {
        if (!::continuousPages.isInitialized) return
        continuousPages.scaleX = 1f
        continuousPages.scaleY = 1f
        continuousPages.translationX = 0f
        continuousPages.translationY = 0f
        continuousPages.pivotX = 0f
        continuousPages.pivotY = 0f
    }

    /** Reinicia todo el estado del pinch (al reconstruir o salir del continuo). */
    private fun resetContinuousZoomState() {
        resetContinuousLiveTransform()
        continuousLayoutLocked = false
        continuousZoomConsolidating = false
        continuousPinchBaseZoom = 1f
        continuousPinchBaseWidth = 0
        pendingContinuousScrollTarget = -1
        pendingContinuousScrollXTarget = -1
        pendingContinuousScrollDeltaY = 0
    }

    /**
     * Zoom en vivo sin re-layout: escala continuousPages alrededor del punto
     * inicial de los dedos y la traslada para que ese punto siga al foco
     * actual. No escribe layoutParams ni pide layout: un solo frame fluido.
     */
    private fun applyContinuousLiveTransform(focusX: Float, focusY: Float) {
        continuousPinchCurrentX = focusX
        continuousPinchCurrentY = focusY
        if (!::continuousPages.isInitialized) return
        val s = (continuousZoom / continuousPinchBaseZoom).coerceAtLeast(0.01f)
        continuousPages.pivotX = continuousPinchPivotX
        continuousPages.pivotY = continuousPinchPivotY
        continuousPages.scaleX = s
        continuousPages.scaleY = s
        continuousPages.translationX = focusX - continuousPinchStartX
        continuousPages.translationY = focusY - continuousPinchStartY
    }

    /**
     * Al soltar el pinch: quitar la transformación temporal y consolidar UNA
     * vez el ancho/altos reales, conservando bajo los dedos el mismo punto
     * de la tira (en horizontal y en vertical).
     */
    private fun endContinuousPinch() {
        if (!continuousLayoutLocked) return
        resetContinuousLiveTransform()
        val zoomChanged = Math.abs(continuousZoom - continuousPinchBaseZoom) > 0.0005f
        if (!zoomChanged || continuousViews.isEmpty() ||
            state != State.READING || !isContinuousMode()
        ) {
            pendingContinuousScrollTarget = -1
            pendingContinuousScrollXTarget = -1
            pendingContinuousScrollDeltaY = 0
            continuousLayoutLocked = false
            continuousZoomConsolidating = false
            return
        }
        val oldWidth = continuousPinchBaseWidth.coerceAtLeast(1)
        val newWidth = continuousStripWidth()
        if (newWidth == continuousContentWidth) {
            // El redondeo no cambió el ancho: no hay layout nuevo que aplicar.
            pendingContinuousScrollTarget = -1
            pendingContinuousScrollXTarget = -1
            continuousLayoutLocked = false
            continuousZoomConsolidating = false
            return
        }
        val newAnchorY = continuousAnchorYForWidth(continuousPinchAnchorY, newWidth)
        val viewport = resources.displayMetrics.widthPixels
        val p0 = continuousPinchStartX - continuousPinchPagesLeft
        val ratio = newWidth.toFloat() / oldWidth
        val desiredLeft = continuousPinchCurrentX - ratio * p0
        val targetX = if (newWidth >= viewport) {
            Math.round(-desiredLeft).coerceIn(0, (newWidth - viewport).coerceAtLeast(0))
        } else {
            0
        }
        val focusViewportY = continuousPinchCurrentY - continuousPinchScrollTop
        val targetY = Math.round(continuousPages.top + newAnchorY - focusViewportY)
            .coerceAtLeast(0)
        pendingContinuousScrollTarget = targetY
        pendingContinuousScrollXTarget = targetX
        continuousZoomConsolidating = true
        applyContinuousZoomLayout()
        // El listener de layout de continuousPages aplica los scrolls
        // pendientes y llama a finishContinuousZoomConsolidation(); este
        // respaldo evita que el lock quede tomado si no hubiera layout.
        continuousPages.postDelayed({
            if (continuousZoomConsolidating) finishContinuousZoomConsolidation()
        }, 64L)
    }

    private fun finishContinuousZoomConsolidation() {
        if (!continuousZoomConsolidating) return
        continuousZoomConsolidating = false
        continuousLayoutLocked = false
        if (state == State.READING && isContinuousMode()) {
            // La página visible y la cola de renders se calculan ya con la
            // posición consolidada (el scroll aplicado con el lock activo no
            // actualizó currentPage). La ventana visible se marca obsoleta
            // aquí, ya con la página correcta, para re-renderizar nítida.
            onContinuousScroll(continuousScroll.scrollY)
            rerenderContinuousWindow()
            requestNextContinuousPage()
        }
    }

    /**
     * Posición Y (relativa a continuousPages) que ocupará en la nueva
     * geometría el punto que estaba en [anchorLocalY] con el ancho viejo:
     * localiza página y fracción dentro de ella y las traslada al alto nuevo.
     */
    private fun continuousAnchorYForWidth(anchorLocalY: Float, newWidth: Int): Float {
        if (continuousViews.isEmpty()) return 0f
        var newBase = continuousPages.paddingTop.toFloat()
        for (i in continuousViews.indices) {
            val image = continuousViews[i]
            val oldTop = image.top.toFloat()
            val oldHeight = image.height.toFloat()
            val aspect = continuousAspects.getOrElse(i) { 0f }
                .takeIf { it > 0f } ?: DEFAULT_PAGE_ASPECT
            val newHeight = (newWidth * aspect).toInt().coerceAtLeast(1).toFloat()
            val margin = ((image.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin ?: 0)
                .toFloat()
            if (anchorLocalY < oldTop + oldHeight || i == continuousViews.lastIndex) {
                val frac = if (oldHeight > 0f) {
                    ((anchorLocalY - oldTop) / oldHeight).coerceIn(0f, 1f)
                } else {
                    0f
                }
                return newBase + frac * newHeight
            }
            newBase += newHeight + margin
        }
        return newBase
    }

    /**
     * Aplica la geometría del zoom a la tira: ensancha el ScrollView y todas
     * las páginas y escala sus altos según el aspecto conocido. Solo se llama
     * al consolidar el pinch (no por frame).
     */
    private fun applyContinuousZoomLayout() {
        if (continuousViews.isEmpty()) return
        val oldWidth = continuousContentWidth
        val width = continuousStripWidth()
        if (width == oldWidth) return
        continuousContentWidth = width
        continuousScroll.layoutParams = continuousScroll.layoutParams.apply {
            this.width = width
        }
        continuousPages.layoutParams = continuousPages.layoutParams.apply {
            this.width = width
        }
        applyContinuousStripGravity(width)
        for (i in continuousViews.indices) {
            val image = continuousViews[i]
            val aspect = continuousAspects.getOrElse(i) { 0f }
                .takeIf { it > 0f } ?: DEFAULT_PAGE_ASPECT
            image.layoutParams = image.layoutParams.apply {
                this.width = width
                height = (width * aspect).toInt().coerceAtLeast(1)
            }
        }
        continuousScroll.requestLayout()
    }

    /**
     * Marca la ventana visible como obsoleta y la vuelve a pedir al ancho
     * actual. No borra las imágenes: cada página se sustituye cuando llega su
     * render nuevo (antes se quedaba en blanco y parpadeaba).
     */
    private fun rerenderContinuousWindow() {
        if (state != State.READING || !isContinuousMode()) return
        if (continuousViews.isEmpty()) return
        continuousPending.clear()
        val lo = (currentPage - CONTINUOUS_WINDOW).coerceAtLeast(0)
        val hi = (currentPage + CONTINUOUS_WINDOW).coerceAtMost(continuousViews.size - 1)
        for (i in lo..hi) {
            continuousStale.add(i)
        }
        ensureContinuousWindow(currentPage)
    }

    /** Ancho de la tira: el de la pantalla por el zoom (sin tope de render). */
    private fun continuousStripWidth(): Int =
        (resources.displayMetrics.widthPixels * continuousZoom).toInt().coerceAtLeast(1)

    /**
     * Centra la tira en horizontal cuando el zoom la hace más estrecha que la
     * pantalla; si ocupa más, queda a la izquierda para desplazarse con el
     * HorizontalScrollView.
     */
    private fun applyContinuousStripGravity(width: Int) {
        val params = continuousScroll.layoutParams as? FrameLayout.LayoutParams ?: return
        val viewport = resources.displayMetrics.widthPixels
        val gravity = if (width < viewport) {
            Gravity.CENTER_HORIZONTAL
        } else {
            Gravity.TOP or Gravity.START
        }
        if (params.gravity != gravity) {
            params.gravity = gravity
            continuousScroll.layoutParams = params
        }
    }

    /** Ancho de render de la tira: el de la pantalla por el zoom, acotado. */
    private fun continuousRenderWidth(): Int =
        (computeTargetWidthPx() * continuousZoom).toInt().coerceIn(1, MAX_RENDER_WIDTH_PX)

    /** Alterna entre una página y continuo desde el menú del lector. */
    private fun toggleReadingViewMode() {
        if (state != State.READING) return
        prefs.readingViewMode = if (isContinuousMode()) {
            Prefs.READING_MODE_PAGE
        } else {
            Prefs.READING_MODE_CONTINUOUS
        }
        applyReadingViewMode()
        if (isContinuousMode()) {
            buildContinuousPages()
        } else {
            pageView.post {
                if (state == State.READING) {
                    requestCurrentPage(resetZoom = true, applyZoomAfter = null)
                }
            }
        }
    }

    private fun shareDocument(uriString: String, name: String) {
        val uri = try {
            Uri.parse(uriString)
        } catch (e: Exception) {
            return
        }
        val mime = when {
            isComicName(name) -> "application/vnd.comicbook+zip"
            isEpubName(name) -> "application/epub+zip"
            else -> "application/pdf"
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(contentResolver, name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, getString(R.string.share_chooser_title)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.error_no_picker, Toast.LENGTH_SHORT).show()
        }
    }

    /** Doble confirmación antes de borrar un archivo del almacenamiento. */
    private fun confirmDeleteDocument(item: LibraryItem) {
        val uri = item.uri ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_confirm_title)
            .setMessage(getString(R.string.delete_confirm_message, item.title))
            .setPositiveButton(R.string.delete_confirm) { _, _ ->
                deleteStoredDocument(uri)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Borra el documento con DocumentsContract (requiere permiso de
     * escritura del proveedor; si no lo hay se avisa sin tocar nada más) y
     * limpia sus entradas de recientes/favoritos. Si era el documento
     * abierto, se cierra antes.
     */
    private fun deleteStoredDocument(uriString: String) {
        if (state == State.READING && prefs.lastUri == uriString) {
            closeDocument()
        }
        val deleted = try {
            DocumentsContract.deleteDocument(contentResolver, Uri.parse(uriString))
        } catch (e: Exception) {
            false
        }
        if (!deleted) {
            Toast.makeText(this, R.string.delete_error, Toast.LENGTH_SHORT).show()
            return
        }
        prefs.removeRecentPdf(uriString)
        prefs.removeFavoritePdf(uriString)
        if (prefs.lastUri == uriString) {
            prefs.clearLastDocument()
        }
        Toast.makeText(this, R.string.delete_done, Toast.LENGTH_SHORT).show()
        refreshLibrary()
    }

    /** Mensaje de error de apertura según la fuente activa. */
    private fun openErrorMessage(): String = getString(
        if (controller === comicController) R.string.error_open_comic else R.string.error_open
    )

    /** True si el nombre visible corresponde a un cómic CBZ (ZIP de imágenes). */
    private fun isComicName(name: String): Boolean =
        name.trim().lowercase(java.util.Locale.ROOT).endsWith(".cbz")

    /** True si el nombre visible corresponde a un EPUB. */
    private fun isEpubName(name: String): Boolean =
        name.trim().lowercase(java.util.Locale.ROOT).endsWith(".epub")

    /**
     * Marca o desmarca un PDF como favorito (persistido en Prefs, sin
     * duplicados). En la biblioteca se reconstruyen las filas (secciones y
     * estrellas); en lectura el menú se recalcula al abrirse de nuevo.
     */
    private fun toggleFavorite(uri: String, name: String) {
        val nowFavorite = prefs.toggleFavoritePdf(uri, name)
        Toast.makeText(
            this,
            if (nowFavorite) R.string.favorite_added else R.string.favorite_removed,
            Toast.LENGTH_SHORT
        ).show()
        if (state != State.READING) {
            rebuildLibraryItems()
        }
    }

    private fun showRemoveFolderDialog(item: LibraryItem) {
        val folderUri = item.folderUri ?: return
        val folderName = libraryFolderNames[folderUri]?.ifBlank { null }
            ?: item.subtitle.ifBlank { getString(R.string.library_folder_fallback) }
        AlertDialog.Builder(this)
            .setTitle(R.string.library_remove_folder_title)
            .setMessage(getString(R.string.library_remove_folder_message, folderName))
            .setPositiveButton(R.string.library_remove_confirm) { _, _ ->
                // Recientes que venían de esta carpeta dejan de tener sentido:
                // se retiran también (el archivo en disco no se toca).
                for (pdf in libraryScannedPdfs) {
                    if (pdf.folderUri == folderUri) {
                        prefs.removeRecentPdf(pdf.uri)
                    }
                }
                prefs.removeLibraryFolder(folderUri)
                try {
                    contentResolver.releasePersistableUriPermission(
                        Uri.parse(folderUri),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                    // Sin permiso que liberar o ya revocado: no pasa nada.
                }
                refreshLibrary()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showRemoveRecentDialog(item: LibraryItem) {
        val uri = item.uri ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.library_remove_recent_title)
            .setMessage(getString(R.string.library_remove_recent_message, item.title))
            .setPositiveButton(R.string.library_remove_confirm) { _, _ ->
                prefs.removeRecentPdf(uri)
                // Sin reescanear: si el PDF está en una carpeta, reaparece ahí.
                rebuildLibraryItems()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Adaptador de la biblioteca (sin RecyclerView): tres tipos de vista
     * (0 cabecera, 1 PDF en lista y 2 fila Grid de tarjetas). Las cabeceras
     * no son pulsables; el resto sí.
     */
    private inner class LibraryAdapter : BaseAdapter() {

        override fun getCount(): Int = libraryRows.size

        override fun getItem(position: Int): Any = libraryRows[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getViewTypeCount(): Int = 3

        override fun getItemViewType(position: Int): Int = when (libraryRows[position]) {
            is LibraryRow.Header -> 0
            is LibraryRow.Pdf -> 1
            is LibraryRow.Grid -> 2
        }

        override fun isEnabled(position: Int): Boolean =
            libraryRows[position] !is LibraryRow.Header

        override fun areAllItemsEnabled(): Boolean = false

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val inflater = LayoutInflater.from(parent.context)
            val row = libraryRows[position]
            return when (row) {
                is LibraryRow.Header -> {
                    val headerView = if (convertView != null && convertView.tag == HEADER_TAG) {
                        convertView
                    } else {
                        inflater.inflate(R.layout.item_library_header, parent, false).apply {
                            tag = HEADER_TAG
                        }
                    }
                    (headerView as TextView).text = row.title
                    headerView
                }
                is LibraryRow.Pdf -> {
                    val item = row.item
                    val rowView = if (convertView != null && convertView.tag == PDF_TAG) {
                        convertView
                    } else {
                        inflater.inflate(R.layout.item_library_pdf, parent, false).apply {
                            tag = PDF_TAG
                        }
                    }
                    rowView.findViewById<TextView>(R.id.libraryItemTitle).text = item.title
                    rowView.findViewById<TextView>(R.id.libraryItemSubtitle).text = item.subtitle
                    val favoriteView =
                        rowView.findViewById<ImageButton>(R.id.libraryItemFavoriteButton)
                    favoriteView.setImageResource(
                        if (item.isFavorite) {
                            R.drawable.ic_star_filled
                        } else {
                            R.drawable.ic_star_outline
                        }
                    )
                    favoriteView.imageTintList = ColorStateList.valueOf(
                        themeColor(
                            if (item.isFavorite) R.attr.pdfAccentText else R.attr.pdfTextSecondary
                        )
                    )
                    favoriteView.contentDescription = getString(
                        if (item.isFavorite) R.string.favorite_remove else R.string.favorite_add
                    )
                    // El botón no es focusable en el XML y tiene su propio
                    // listener: pulsar la estrella no abre el PDF.
                    favoriteView.setOnClickListener {
                        item.uri?.let { uri -> toggleFavorite(uri, item.title) }
                    }
                    // El clic va en la propia fila: con un hijo pulsable
                    // (la estrella) ListView deja de entregar el clic del item.
                    rowView.setOnClickListener { openLibraryItem(item) }
                    rowView.setOnLongClickListener {
                        onLibraryPdfLongClick(item)
                        true
                    }
                    rowView
                }
                is LibraryRow.Grid -> {
                    val gridRow = if (convertView != null && convertView.tag == GRID_TAG) {
                        convertView as LinearLayout
                    } else {
                        inflater.inflate(R.layout.item_library_grid_row, parent, false)
                            .apply { tag = GRID_TAG } as LinearLayout
                    }
                    // Ajustar el número de tarjetas al de celdas de la fila:
                    // inflar las que falten (con parent la fila, sin adjuntar
                    // aún) y quitar las que sobren de una fila anterior.
                    while (gridRow.childCount > row.cells.size) {
                        gridRow.removeViewAt(gridRow.childCount - 1)
                    }
                    while (gridRow.childCount < row.cells.size) {
                        val card = inflater.inflate(
                            R.layout.item_library_card,
                            gridRow,
                            false
                        )
                        gridRow.addView(card)
                    }
                    row.cells.forEachIndexed { index, cell ->
                        val card = gridRow.getChildAt(index)
                        val holder = (card.tag as? CardHolder) ?: CardHolder(
                            card.findViewById(R.id.libraryCardThumb),
                            card.findViewById(R.id.libraryCardPlaceholder),
                            card.findViewById(R.id.libraryCardFavoriteButton),
                            card.findViewById(R.id.libraryCardTitle),
                            card.findViewById(R.id.libraryCardSubtitle)
                        ).also { card.tag = it }
                        bindLibraryCard(card, holder, cell)
                    }
                    gridRow
                }
            }
        }

        /**
         * Enlaza una celda de la cuadrícula: celda null = hueco invisible
         * sin listeners; con item = tarjeta visible con miniatura (caché o
         * placeholder hasta que llegue), estrella y pulsaciones.
         */
        private fun bindLibraryCard(card: View, holder: CardHolder, item: LibraryItem?) {
            if (item == null) {
                card.visibility = View.INVISIBLE
                card.setOnClickListener(null)
                card.setOnLongClickListener(null)
                holder.favoriteButton.setOnClickListener(null)
                holder.thumb.setTag(R.id.libraryCardThumb, null)
                holder.thumb.setImageDrawable(null)
                return
            }
            card.visibility = View.VISIBLE
            holder.title.text = item.title
            holder.subtitle.text = item.subtitle
            holder.favoriteButton.setImageResource(
                if (item.isFavorite) {
                    R.drawable.ic_star_filled
                } else {
                    R.drawable.ic_star_outline
                }
            )
            holder.favoriteButton.imageTintList = ColorStateList.valueOf(
                themeColor(
                    if (item.isFavorite) R.attr.pdfAccentText else R.attr.pdfTextSecondary
                )
            )
            holder.favoriteButton.contentDescription = getString(
                if (item.isFavorite) R.string.favorite_remove else R.string.favorite_add
            )
            card.setOnClickListener { openLibraryItem(item) }
            card.setOnLongClickListener { onLibraryPdfLongClick(item) }
            holder.favoriteButton.setOnClickListener {
                item.uri?.let { uri -> toggleFavorite(uri, item.title) }
            }
            val uriString = item.uri
            holder.thumb.setTag(R.id.libraryCardThumb, uriString)
            val cached = uriString?.let { thumbCache.get(it) }
            if (uriString != null && cached != null && !cached.isRecycled) {
                holder.thumb.setImageBitmap(cached)
                holder.placeholder.visibility = View.GONE
            } else {
                holder.thumb.setImageDrawable(null)
                holder.placeholder.visibility = View.VISIBLE
                if (uriString != null) {
                    boundThumbViews.add(WeakReference(holder.thumb))
                    requestThumbnail(uriString)
                }
            }
        }

    }

    // ------------------------------------------------------------------
    // Estados de la UI
    // ------------------------------------------------------------------

    private fun setState(newState: State) {
        state = newState
        emptyLayout.visibility = if (newState == State.EMPTY) View.VISIBLE else View.GONE
        loadingText.visibility = if (newState == State.LOADING) View.VISIBLE else View.GONE
        errorLayout.visibility = if (newState == State.ERROR) View.VISIBLE else View.GONE
        if (::libraryAddButton.isInitialized) {
            libraryAddButton.visibility = if (newState == State.EMPTY) View.VISIBLE else View.GONE
        }
        // La barra solo se ve en READING (y si no está oculta por toque); esto
        // también pone el inset de PdfPageView a 0 fuera de READING.
        applyControlsVisibility()
        applyReadingViewMode()
        // El modo inmersivo solo vale en READING: al cambiar de estado se
        // reaplica (restaura las barras al volver a la biblioteca).
        applyFullscreenUi()
    }

    // ------------------------------------------------------------------
    // Barra inferior ocultable y modo de ajuste
    // ------------------------------------------------------------------

    /**
     * Muestra la barra solo si estamos en READING y [controlsVisible], y pasa
     * a [PdfPageView] la altura de la barra más su margen inferior como inset
     * (0 si no se ve), para que la página se ajuste por encima de ella. El
     * margen es el inset real de navegación en Android 15+ (ver
     * [updateBottomBarInset]); en Android < 15 es 0 porque el sistema ya
     * encaja la ventana. Si la barra aún no está medida se usa una altura
     * estimada y el OnLayoutChangeListener de la barra corrige el valor
     * exacto en cuanto se mide.
     */
    private fun applyControlsVisibility() {
        val showBar = state == State.READING && controlsVisible
        bottomBar.visibility = if (showBar) View.VISIBLE else View.GONE

        val insetPx = if (showBar) {
            val barHeight = if (bottomBar.height > 0) bottomBar.height else bottomBarFallbackHeightPx()
            val barMargin = (bottomBar.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin ?: 0
            barHeight + barMargin
        } else {
            0
        }
        pageView.setBottomInset(insetPx)
        // En continuo la barra se superpone: dejar hueco al final de la tira.
        if (::continuousPages.isInitialized) {
            continuousPages.setPadding(0, 0, 0, insetPx)
        }
    }

    // Altura estimada de la barra si aún no está medida: botones de 48dp más
    // el padding vertical del layout (8dp arriba + 8dp abajo) = 64dp.
    private fun bottomBarFallbackHeightPx(): Int {
        val density = resources.displayMetrics.density
        return (BOTTOM_BAR_FALLBACK_HEIGHT_DP * density + 0.5f).toInt().coerceAtLeast(1)
    }

    /** Toque simple sobre la página: alterna la barra (solo en READING). */
    private fun toggleControlsVisibility() {
        if (state != State.READING) return
        controlsVisible = !controlsVisible
        applyControlsVisibility()
        // Primera ocultación de la sesión: avisar de cómo recuperar la barra.
        if (!controlsVisible && !controlsHintShown) {
            controlsHintShown = true
            Toast.makeText(this, R.string.controls_hint, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Alterna el modo pantalla completa del lector: oculta las barras del
     * sistema (inmersivo sticky) mientras se lee. La preferencia se
     * recuerda para próximos PDFs, pero al volver a la biblioteca las
     * barras siempre se restauran.
     */
    private fun toggleFullscreenReading() {
        prefs.fullscreenReading = !prefs.fullscreenReading
        applyFullscreenUi()
        updateFullscreenButton()
    }

    private fun updateFullscreenButton() {
        if (!::fullscreenButton.isInitialized) return
        val fullscreen = prefs.fullscreenReading
        fullscreenButton.setImageResource(
            if (fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen
        )
        fullscreenButton.contentDescription = getString(
            if (fullscreen) R.string.fullscreen_exit else R.string.fullscreen_enter
        )
    }

    /**
     * Alterna la orientación forzada de la actividad en lectura (al girar el
     * dispositivo ya lo hace solo). Al cerrar el documento se restablece
     * SCREEN_ORIENTATION_UNSPECIFIED y la biblioteca vuelve a rotar libre.
     */
    private fun toggleReadingOrientation() {
        if (state != State.READING) return
        val landscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        Toast.makeText(
            this,
            if (landscape) R.string.orientation_portrait else R.string.orientation_landscape,
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Aplica el eje de deslizamiento guardado para este PDF (el suyo
     * propio o, si no tiene, el global heredado) antes de pedir la página.
     */
    private fun applySwipeOrientationForDocument(uriString: String) {
        val vertical = prefs.swipeOrientationFor(uriString) == Prefs.SWIPE_VERTICAL
        pageView.setSwipeHorizontal(!vertical)
    }

    /** Cambia y persiste el eje de deslizamiento solo para el PDF actual. */
    private fun toggleSwipeDirectionForCurrentDocument() {
        if (state != State.READING) return
        val uri = prefs.lastUri ?: return
        val nowVertical = prefs.swipeOrientationFor(uri) != Prefs.SWIPE_VERTICAL
        prefs.setSwipeOrientationFor(
            uri,
            if (nowVertical) Prefs.SWIPE_VERTICAL else Prefs.SWIPE_HORIZONTAL
        )
        pageView.setSwipeHorizontal(!nowVertical)
        Toast.makeText(
            this,
            if (nowVertical) {
                R.string.swipe_direction_vertical_applied
            } else {
                R.string.swipe_direction_horizontal_applied
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Aplica el modo inmersivo solo en READING con la preferencia activa.
     * En biblioteca/carga/error las barras del sistema quedan visibles.
     * API 19+ (minSdk 23): flags de systemUiVisibility.
     */
    private fun applyFullscreenUi() {
        val wantFullscreen = state == State.READING && prefs.fullscreenReading
        isFullscreenApplied = wantFullscreen
        val decor = window.decorView
        if (wantFullscreen) {
            decor.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        } else {
            // En tema claro, iconos oscuros en la barra de estado (API 23+);
            // en oscuro, los claros por defecto.
            decor.systemUiVisibility = if (prefs.themeMode == Prefs.THEME_LIGHT) {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            } else {
                View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
        // Sin inmersivo, desde Android 15 la ventana se dibuja bajo la barra
        // de navegación: se le da a la barra del lector el inset real medido
        // para que sus botones sigan siendo pulsables. En Android < 15 el
        // sistema ya encaja la ventana y el margen queda en 0 (hueco doble).
        updateBottomBarInset()
    }

    /**
     * Aplica el inset inferior real a la barra del lector: 0 en Android < 15
     * (el sistema ya encaja la ventana) y, en Android 15+ con edge-to-edge,
     * el alto real de la barra de navegación mientras no estemos en inmersivo.
     */
    private fun updateBottomBarInset() {
        if (!::bottomBar.isInitialized) return
        val params = bottomBar.layoutParams as? FrameLayout.LayoutParams ?: return
        val wantFullscreen = state == State.READING && prefs.fullscreenReading
        val inset = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            !wantFullscreen
        ) {
            navigationBarInsetPx
        } else {
            0
        }
        if (params.bottomMargin != inset) {
            params.bottomMargin = inset
            bottomBar.layoutParams = params
            if (state == State.READING) applyControlsVisibility()
        }
    }

    // Modo de ajuste guardado en Prefs, convertido al enum de la vista.
    private fun fitModeFromPrefs(): PdfPageView.FitMode = when (prefs.lastFitMode) {
        PdfPageView.FitMode.PAGE.name -> PdfPageView.FitMode.PAGE
        PdfPageView.FitMode.HEIGHT.name -> PdfPageView.FitMode.HEIGHT
        else -> PdfPageView.FitMode.WIDTH
    }

    // Aplica un modo elegido: la vista baja el zoom a 1, se persiste el modo
    // y también el zoom resultante (setFitMode no avisa como un gesto de zoom).
    private fun applyFitMode(mode: PdfPageView.FitMode) {
        pageView.setFitMode(mode)
        prefs.lastFitMode = mode.name
        prefs.lastZoom = pageView.getZoom()
    }

    /** Diálogo con los tres modos de ajuste; marca el activo. */
    private fun showFitModeDialog() {
        val modes = arrayOf(
            PdfPageView.FitMode.WIDTH,
            PdfPageView.FitMode.PAGE,
            PdfPageView.FitMode.HEIGHT
        )
        val labels = arrayOf(
            getString(R.string.fit_mode_width),
            getString(R.string.fit_mode_page),
            getString(R.string.fit_mode_height)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.fit_mode_menu)
            .setSingleChoiceItems(labels, modes.indexOf(pageView.getFitMode())) { dialog, which ->
                dialog.dismiss()
                applyFitMode(modes[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------
    // Tamaño de render y rotación
    // ------------------------------------------------------------------

    /**
     * Ancho objetivo del bitmap: el de la vista (tras el layout) o, si aún es 0,
     * el de la pantalla; siempre acotado para no crear bitmaps enormes.
     * En modo continuo pageView está GONE y conserva el ancho de la última
     * medida (p. ej. el vertical antes de rotar): ahí se usa siempre la
     * medida actual de pantalla, que es el ancho real de la tira.
     */
    private fun computeTargetWidthPx(): Int {
        val base = if (state == State.READING && isContinuousMode()) {
            resources.displayMetrics.widthPixels
        } else if (pageView.width > 0) {
            pageView.width
        } else {
            resources.displayMetrics.widthPixels
        }
        return base.coerceIn(1, MAX_RENDER_WIDTH_PX)
    }

    /**
     * La vista cambió de tamaño (rotación): si el ancho de render cambia,
     * re-renderizar la página actual conservando página y zoom relativo.
     * El modo de ajuste y el inset de la barra los conserva PdfPageView (su
     * onSizeChanged recoloca con la nueva escala base, y el re-render entra
     * con setBitmap(resetZoom=false) reaplicando este zoom).
     * La configuración ya llega aplicada porque la actividad no se recrea.
     */
    private fun onPageViewResized() {
        if (state != State.READING || !controller.isOpen) return
        // En continuo la tira se reconstruye en onConfigurationChanged.
        if (isContinuousMode()) return

        val newTargetWidth = computeTargetWidthPx()
        if (lastTargetWidthPx == 0) {
            // Primera medida útil tras abrir: pedir la página a este ancho.
            lastTargetWidthPx = newTargetWidth
            if (!pageView.hasBitmap()) {
                requestCurrentPage(resetZoom = true, applyZoomAfter = null)
            }
            return
        }
        if (newTargetWidth == lastTargetWidthPx) return

        val zoomToKeep = pageView.getZoom()
        requestCurrentPage(resetZoom = false, applyZoomAfter = zoomToKeep)
    }

    // ------------------------------------------------------------------
    // Ciclo de vida y teclas
    // ------------------------------------------------------------------

    private fun saveReadingPosition() {
        if (state == State.READING && controller.isOpen) {
            prefs.lastPage = currentPage
            prefs.lastZoom = pageView.getZoom()
            prefs.lastFitMode = pageView.getFitMode().name
        }
    }

    override fun onPause() {
        saveReadingPosition()
        super.onPause()
    }

    // La actividad no se recrea al rotar (configChanges): reaplicar el modo
    // inmersivo con la nueva configuración y refrescar el botón.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyFullscreenUi()
        updateFullscreenButton()
        // En continuo la tira se rehace con el nuevo ancho útil.
        if (state == State.READING && isContinuousMode()) {
            buildContinuousPages()
        }
        // En la biblioteca el número de columnas de las tarjetas depende del
        // ancho: reconstruir las filas (y el adaptador) con la nueva medida.
        if (state == State.EMPTY) {
            rebuildLibraryItems()
        }
    }

    // El inmersivo sticky a veces necesita reaplicarse al recuperar el foco.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && state == State.READING && prefs.fullscreenReading) {
            applyFullscreenUi()
        }
    }

    override fun onDestroy() {
        saveReadingPosition()
        // Desvincular el bitmap visible antes de reciclar en el controlador.
        pageView.setBitmap(null, true)
        pdfController.destroy()
        comicController.destroy()
        EpubDocument.close(epubBook)
        epubBook = null
        if (::epubWebView.isInitialized) {
            (epubWebView.parent as? ViewGroup)?.removeView(epubWebView)
            epubWebView.destroy()
        }
        // Miniaturas de la biblioteca: nadie las está dibujando ya.
        // Vaciar ANTES de reciclar: LruCache recalcula el tamaño al vaciarse y
        // un bitmap ya reciclado puede reportar otro tamaño, lo que lanza
        // IllegalStateException ("sizeOf() is reporting inconsistent
        // results") y cierra la app al recrear la actividad (cambio de tema).
        val thumbSnapshot = thumbCache.snapshot()
        thumbCache.evictAll()
        for (bitmap in thumbSnapshot.values) {
            if (!bitmap.isRecycled) {
                try {
                    bitmap.recycle()
                } catch (e: Exception) {
                    // Ya reciclado: el GC termina de liberar.
                }
            }
        }
        boundThumbViews.clear()
        thumbInFlight.clear()
        // Detener el escaneo de la biblioteca y descartar resultados tardíos.
        scanGeneration.incrementAndGet()
        if (::libraryExecutor.isInitialized) {
            libraryExecutor.shutdownNow()
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (state == State.READING) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    goToPage(currentPage + 1)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    goToPage(currentPage - 1)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("El framework sigue admitiendo onBackPressed en Activity")
    override fun onBackPressed() {
        handleBack()
    }

    /**
     * Una sola ruta para atrás, venga del onBackPressed clásico o del
     * callback de predictive back (Android 13+): en lectura (o tras un
     * fallo de apertura) vuelve a la biblioteca; en la biblioteca sale.
     */
    private fun handleBack() {
        if (state == State.READING || state == State.ERROR) {
            closeDocument()
        } else {
            finish()
        }
    }

    companion object {
        private const val REQUEST_OPEN_PDF = 1001
        private const val REQUEST_OPEN_FOLDER = 1002

        // Tope de ancho de render: limita la RAM aunque la pantalla sea grande.
        private const val MAX_RENDER_WIDTH_PX = 1600

        // Altura estimada de la barra si aún no se ha medido (ver layout).
        private const val BOTTOM_BAR_FALLBACK_HEIGHT_DP = 64f

        // Etiquetas del adaptador de biblioteca para no reutilizar una vista
        // del tipo equivocado.
        private const val HEADER_TAG = "library_header"
        private const val PDF_TAG = "library_pdf"
        private const val GRID_TAG = "library_grid"

        private const val TAG = "PDFast"

        // Actualización desde GitHub: release "latest" del repositorio oficial.
        private const val UPDATE_API_URL =
            "https://api.github.com/repos/Acd212/PDFast/releases/latest"
        private const val UPDATE_TIMEOUT_MS = 15000

        // Ancho de render de las miniaturas de portada (px).
        private const val THUMBNAIL_TARGET_WIDTH_PX = 240

        // A partir de este ancho (dp) la barra usa textos compactos.
        private const val NARROW_BAR_WIDTH_DP = 420f

        // Modo continuo: páginas cargadas a cada lado y aspecto provisional
        // (alto/ancho) de una página A4 mientras no se conoce el real.
        private const val CONTINUOUS_WINDOW = 2

        // Zoom de la tira continua: puede alejarse por debajo de 1 para ver
        // la página completa, y acercarse hasta el máximo.
        private const val MIN_CONTINUOUS_ZOOM = 0.2f
        private const val MAX_CONTINUOUS_ZOOM = 4f
        private const val DEFAULT_PAGE_ASPECT = 1.4f
    }
}
