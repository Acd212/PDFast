package org.pdfast

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator

/**
 * Vista que dibuja la página renderizada a pantalla completa, con zoom
 * (pinch 1x–4x respecto a la escala base del modo de ajuste) y arrastre (pan).
 * Doble toque: alterna entre zoom 1 (ajuste del modo actual) y 2x.
 * Toque simple confirmado: avisa a [onSingleTapListener] (p. ej. para ocultar
 * o mostrar los controles de la actividad).
 * Deslizar con zoom ~1 en el eje configurado ([setSwipeHorizontal]): la
 * página sigue al dedo mientras dura el gesto y, al soltar por encima del
 * umbral, se desliza fuera con una animación ([SWIPE_OUT_DURATION_MS]) y
 * solo entonces avisa a [onPageSwipeListener] para cambiar de página (con
 * zoom > 1 el arrastre sigue siendo solo pan). La página nueva puede
 * entrar deslizándose desde el borde opuesto ([prepareEnterFromEdge] +
 * [setBitmap] con resetZoom, [SWIPE_IN_DURATION_MS]), y al soltar sin
 * superar el umbral la página retrocede animada a su sitio
 * ([SWIPE_BACK_DURATION_MS]). Durante cualquiera de estas animaciones los
 * gestos se consumen sin procesar.
 *
 * Modos de ajuste ([FitMode]): la escala base depende del modo y del área
 * útil, que excluye la zona inferior ocupada por la barra de controles:
 *   - WIDTH:  anchoVista / anchoBitmap
 *   - HEIGHT: altoUtil / altoBitmap
 *   - PAGE:   min(escala WIDTH, escala HEIGHT) (la página entera visible)
 * El área útil es y = 0..viewportHeight, con
 * viewportHeight = (altura - bottomInsetPx).coerceAtLeast(1). La vista ocupa
 * toda la pantalla y el fondo oscuro la llena entera; solo la página se
 * ajusta/centra dentro del área útil, para no quedar bajo la barra.
 *
 * Modelo de transformación: la escala absoluta es
 *   escalaBase (según [FitMode]) * zoomRelativo
 * y el desplazamiento (offsetX/offsetY) es la esquina superior izquierda del
 * bitmap ya escalado, en píxeles de la vista (offsetY en 0..viewportHeight).
 * Todo se calcula con campos reutilizables: [onDraw] no asigna objetos.
 *
 * Sin capa hardware (el coste de memoria no compensa en una tablet de 1 GB).
 */
class PdfPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Modo de ajuste de la página al área útil (sin la barra inferior). */
    enum class FitMode {
        WIDTH,
        PAGE,
        HEIGHT
    }

    // Estado del gesto de un dedo con zoom ~1: aún sin decidir el eje,
    // paginando por deslizamiento o haciendo pan normal.
    private enum class SwipeGestureState {
        NONE,
        UNDECIDED,
        PAGING,
        PANNING
    }

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 4f
        // Suelo absoluto del zoom relativo al alejar (ver minZoomFor): evita
        // valores absurdos con páginas de aspecto extremo.
        private const val MIN_ZOOM_OUT = 0.05f
        // Feedback visual al paginar deslizando: la página sigue al dedo
        // atenuada y con un tope de desplazamiento.
        private const val SWIPE_ATTENUATION = 0.7f
        private const val SWIPE_MAX_FRACTION = 0.35f
        // Umbral de cambio de página al soltar: fracción de la dimensión
        // de la vista en el eje del deslizamiento (mínimo 2 * touchSlop).
        private const val SWIPE_THRESHOLD_FRACTION = 0.15f
        // Duraciones de las animaciones de deslizamiento (framework,
        // ValueAnimator): salida de la página vieja, entrada de la nueva
        // y retroceso (snap-back) sin cambio de página. Cortas: la página
        // vecina ya está precargada y un cambio de página debe sentirse
        // inmediato (antes 320/340 ms se notaban lentos).
        private const val SWIPE_OUT_DURATION_MS = 200L
        private const val SWIPE_IN_DURATION_MS = 220L
        private const val SWIPE_BACK_DURATION_MS = 200L
    }

    /** Aviso opcional cuando cambia el tamaño de la vista (p. ej. al rotar). */
    var onSizeChangedListener: ((width: Int, height: Int) -> Unit)? = null

    /** Aviso opcional cuando termina un gesto de zoom (para persistir el zoom). */
    var onZoomChangedListener: ((zoom: Float) -> Unit)? = null

    /**
     * Aviso opcional de toque simple confirmado. Un arrastre/pan o un pinch
     * no lo disparan (lo distingue el [GestureDetector]); el doble toque
     * sigue funcionando por separado.
     */
    var onSingleTapListener: (() -> Unit)? = null

    /**
     * Aviso opcional de deslizamiento para cambiar de página, ya confirmado
     * al soltar el dedo por encima del umbral y con la animación de salida
     * terminada (la página vieja ya quedó fuera de pantalla): `forward =
     * true` pide la página siguiente, `false` la anterior. Quien escuche
     * puede llamar antes a [prepareEnterFromEdge] para que la página nueva
     * entre deslizándose; si la página pedida no existe, debe llamar a
     * [resetPosition] (o [clearPendingEnter] + recolocación) para que la
     * página actual vuelva a su sitio.
     */
    var onPageSwipeListener: ((forward: Boolean) -> Unit)? = null

    private var bitmap: Bitmap? = null

    // Modo de ajuste actual: define la escala base (zoom 1 = este ajuste).
    private var fitMode: FitMode = FitMode.WIDTH

    // Altura (px) de la zona inferior ocupada por la barra de controles visible.
    private var bottomInsetPx: Int = 0

    // Zoom relativo a la escala base del modo: 1f = página ajustada según fitMode.
    private var zoom: Float = MIN_ZOOM

    // Esquina superior izquierda del bitmap escalado, en coordenadas de la vista.
    private var offsetX: Float = 0f
    private var offsetY: Float = 0f

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    // Fondo del visor (?attr/pdfBackgroundDeep): casi negro en el tema oscuro
    // y gris cálido en el claro, para que la página blanca destaque.
    private val backgroundColor: Int = context.obtainStyledAttributes(
        intArrayOf(R.attr.pdfBackgroundDeep)
    ).let { typed ->
        val color = typed.getColor(0, 0xFF0B0C10.toInt())
        typed.recycle()
        color
    }

    // Última posición conocida del dedo para el arrastre.
    private var lastTouchX: Float = 0f
    private var lastTouchY: Float = 0f
    private var isPanning: Boolean = false

    // Eje de deslizamiento para paginar: true = horizontal (defecto).
    private var swipeHorizontal: Boolean = true

    // Distancia mínima para decidir el eje de un arrastre (framework).
    private val touchSlopPx: Int = ViewConfiguration.get(context).scaledTouchSlop

    // Estado y origen del gesto actual para el deslizamiento de página:
    // punto inicial del dedo y offset de la página al bajarlo (campos
    // reutilizables; onDraw no asigna objetos).
    private var swipeState: SwipeGestureState = SwipeGestureState.NONE
    private var swipeStartX: Float = 0f
    private var swipeStartY: Float = 0f
    private var swipeBaseOffsetX: Float = 0f
    private var swipeBaseOffsetY: Float = 0f

    // Animación de deslizamiento en curso (salida, entrada o retroceso):
    // un único ValueAnimator reutilizado; mientras dura, los gestos se
    // ignoran (ver onTouchEvent). Se cancela sin disparar su callback de
    // fin en setBitmap/onSizeChanged/setBottomInset/setFitMode/setZoom,
    // pinch, doble toque y onDetachedFromWindow.
    private var animator: ValueAnimator? = null
    private var animatingSwipe: Boolean = false

    // Dirección de entrada de la próxima página pedida por swipe, aún sin
    // bitmap: la fija prepareEnterFromEdge y la consume setBitmap con
    // resetZoom=true; setBitmap(null) y resetZoom=false la descartan.
    private var pendingEnterForward: Boolean? = null

    // Interpoladores reutilizables de las animaciones de deslizamiento.
    private val swipeOutInterpolator = DecelerateInterpolator(1.8f)
    private val swipeBackInterpolator = AccelerateDecelerateInterpolator()

    private val scaleGestureDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (animatingSwipe) return false
                applyZoomFactor(detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                notifyZoomChanged()
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            // Toque simple confirmado: GestureDetector ya distingue un pan/pinch.
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // Un toque confirmado justo al empezar una animación no
                // debe alternar la barra en mitad del deslizamiento.
                if (animatingSwipe) return false
                onSingleTapListener?.invoke()
                return true
            }

            override fun onDoubleTap(event: MotionEvent): Boolean {
                if (animatingSwipe) return false
                if (bitmap == null) return false
                // El doble toque interrumpe cualquier animación residual:
                // se cancela y se recoloca antes de aplicar el zoom.
                cancelAnimation()
                pendingEnterForward = null
                restoreAfterSwipe()
                if (Math.abs(zoom - 1f) > 0.01f) {
                    // Volver al ajuste del modo actual (zoom 1), centrado.
                    zoom = MIN_ZOOM
                    fitAndCenter()
                } else {
                    applyZoomFactor(2f, event.x, event.y)
                }
                notifyZoomChanged()
                invalidate()
                return true
            }
        }
    )

    init {
        // Sin capa hardware: pintar el bitmap con Canvas es suficiente.
        setLayerType(View.LAYER_TYPE_NONE, null)
    }

    fun hasBitmap(): Boolean = bitmap != null && bitmap?.isRecycled == false

    /** Zoom relativo actual (1 = ajuste del modo actual, 4 = máximo). */
    fun getZoom(): Float = zoom

    /** Modo de ajuste actual. */
    fun getFitMode(): FitMode = fitMode

    /**
     * Fija el eje de deslizamiento para pasar página: horizontal
     * (izquierda/derecha) si [horizontal] es true, vertical
     * (arriba/abajo) si es false. No reinicia el zoom ni la posición:
     * solo afecta a los gestos que empiecen después.
     */
    fun setSwipeHorizontal(horizontal: Boolean) {
        swipeHorizontal = horizontal
    }

    /** Eje de deslizamiento actual: true = horizontal. */
    fun isSwipeHorizontal(): Boolean = swipeHorizontal

    /**
     * Cambia el modo de ajuste: pone el zoom a 1, recoloca la página con
     * [fitAndCenter] (respetando el inset inferior) e invalida.
     * No notifica [onZoomChangedListener]: es un cambio programático, no un
     * gesto; quien llama decide si persiste el zoom resultante.
     */
    fun setFitMode(mode: FitMode) {
        // Un cambio de modo cancela la animación en curso: el nuevo ajuste
        // recoloca la página desde la posición de reposo, no desde el aire.
        cancelAnimation()
        pendingEnterForward = null
        swipeState = SwipeGestureState.NONE
        isPanning = false
        fitMode = mode
        zoom = MIN_ZOOM
        fitAndCenter()
        invalidate()
    }

    /**
     * Fija la altura (px) de la zona inferior ocupada por la barra de
     * controles visible (0 si está oculta). La página se ajusta/centra en
     * el área útil 0..viewportHeight, nunca bajo la barra.
     * Al cambiar el inset: con zoom ~1 se reajusta con [fitAndCenter]; con
     * zoom > 1 se conserva el punto central del contenido (misma lógica que
     * en [onSizeChanged]) y se limita el pan. Invalida.
     */
    fun setBottomInset(insetPx: Int) {
        val newInsetPx = insetPx.coerceAtLeast(0)
        if (newInsetPx == bottomInsetPx) return

        // La lógica de abajo recoloca con fitAndCenter/clampPan (las
        // animaciones de deslizamiento solo ocurren con zoom ~1), así que
        // basta cancelar la animación y descartar una entrada pendiente.
        cancelAnimation()
        pendingEnterForward = null
        swipeState = SwipeGestureState.NONE
        isPanning = false

        val current = bitmap
        val oldViewportHeightPx = viewportHeightPx()
        var preserveCenter = false
        var centerContentX = 0f
        var centerContentY = 0f
        if (current != null && !current.isRecycled && width > 0 && height > 0 &&
            current.width > 0 && current.height > 0 && zoom > 1.0001f
        ) {
            // Punto del contenido bajo el centro del área útil, con el inset viejo.
            val oldAbsoluteScale = baseScale(current, width, oldViewportHeightPx) * zoom
            if (oldAbsoluteScale > 0f) {
                centerContentX = (width / 2f - offsetX) / oldAbsoluteScale
                centerContentY = (oldViewportHeightPx / 2f - offsetY) / oldAbsoluteScale
                preserveCenter = true
            }
        }

        bottomInsetPx = newInsetPx

        if (zoom <= 1.0001f) {
            fitAndCenter()
        } else if (preserveCenter && current != null) {
            val newViewportHeightPx = viewportHeightPx()
            val newAbsoluteScale = baseScale(current, width, newViewportHeightPx) * zoom
            if (newAbsoluteScale > 0f) {
                offsetX = width / 2f - centerContentX * newAbsoluteScale
                offsetY = newViewportHeightPx / 2f - centerContentY * newAbsoluteScale
            }
            clampPan()
        } else {
            clampPan()
        }
        invalidate()
    }

    /**
     * Fija el zoom relativo (1..4) manteniendo estable el centro del área útil.
     * Pensado para restaurar el zoom guardado tras recibir un bitmap nuevo.
     */
    fun setZoom(newZoom: Float) {
        // Cancelar una animación en curso y recolocar antes de aplicar el
        // zoom desde el centro: si no, el zoom se tomaría desde un offset
        // en el aire (p. ej. justo tras una entrada animada) y el clamp
        // dejaría la página en un borde inesperado.
        cancelAnimation()
        pendingEnterForward = null
        if (hasBitmap()) {
            restoreAfterSwipe()
        }
        applyZoomTo(newZoom, width / 2f, viewportHeightPx() / 2f)
        invalidate()
    }

    /**
     * Recibe un bitmap nuevo.
     * - Con [resetZoom] = true: zoom a 1 y página ajustada según el modo y el
     *   inset actuales (centrada en el área útil si cabe entera).
     * - Con [resetZoom] = false: se conserva el zoom relativo y el punto del
     *   contenido que estaba en el centro sigue en el centro (caso rotación /
     *   re-render a otro ancho), usando las escalas absolutas vieja/nueva.
     */
    fun setBitmap(newBitmap: Bitmap?, resetZoom: Boolean) {
        // Una animación de deslizamiento en curso se cancela sin disparar
        // su callback de fin: no debe pedir otra página por sorpresa.
        cancelAnimation()
        swipeState = SwipeGestureState.NONE
        isPanning = false

        if (newBitmap == null) {
            // Sin bitmap no queda ninguna entrada pendiente colgada.
            pendingEnterForward = null
            bitmap = null
            zoom = MIN_ZOOM
            offsetX = 0f
            offsetY = 0f
            invalidate()
            return
        }

        // Entrada animada pedida por swipe: solo vale con resetZoom (la
        // página nueva entra a zoom 1). Con resetZoom=false (re-render por
        // rotación) se descarta y se conserva centro y zoom como siempre.
        val enterForward: Boolean? = if (resetZoom) pendingEnterForward else null
        pendingEnterForward = null

        val oldBitmap = bitmap
        if (!resetZoom && oldBitmap != null && !oldBitmap.isRecycled &&
            width > 0 && height > 0 && oldBitmap.width > 0 && oldBitmap.height > 0 &&
            newBitmap.width > 0 && newBitmap.height > 0
        ) {
            val viewportH = viewportHeightPx()
            // Punto del contenido (en píxeles del bitmap viejo) bajo el centro.
            val oldAbsoluteScale = baseScale(oldBitmap, width, viewportH) * zoom
            val centerContentX = (width / 2f - offsetX) / oldAbsoluteScale
            val centerContentY = (viewportH / 2f - offsetY) / oldAbsoluteScale

            bitmap = newBitmap
            val newAbsoluteScale = baseScale(newBitmap, width, viewportH) * zoom
            offsetX = width / 2f - centerContentX * newAbsoluteScale
            offsetY = viewportH / 2f - centerContentY * newAbsoluteScale
            clampPan()
        } else {
            bitmap = newBitmap
            if (resetZoom) {
                zoom = MIN_ZOOM
                fitAndCenter()
            } else {
                clampPan()
            }
        }

        if (enterForward != null && width > 0 && height > 0 &&
            newBitmap.width > 0 && newBitmap.height > 0 && !newBitmap.isRecycled
        ) {
            // La página ya está en su posición final (zoom 1, fitAndCenter):
            // desde ahí se anima la entrada desde el borde correspondiente
            // hasta esos offsets finales. En vertical el borde se mide
            // sobre el área útil (0..viewportHeight), no bajo la barra.
            val finalOffsetX = offsetX
            val finalOffsetY = offsetY
            val startOffsetX: Float
            val startOffsetY: Float
            if (swipeHorizontal) {
                startOffsetX = if (enterForward) width.toFloat() else -width.toFloat()
                startOffsetY = finalOffsetY
            } else {
                val viewportHPx = viewportHeightPx().toFloat()
                startOffsetX = finalOffsetX
                startOffsetY = if (enterForward) viewportHPx else -viewportHPx
            }
            startOffsetAnimation(
                fromX = startOffsetX,
                fromY = startOffsetY,
                toX = finalOffsetX,
                toY = finalOffsetY,
                durationMs = SWIPE_IN_DURATION_MS,
                interpolator = swipeOutInterpolator,
                onEnd = null
            )
        } else {
            invalidate()
        }
    }

    /**
     * Marca que la próxima página (pedida por un deslizamiento) debe entrar
     * deslizándose desde el borde opuesto al de salida: `forward = true`
     * (página siguiente) entra desde +dimensión en el eje configurado
     * (borde derecho en horizontal, borde inferior del área útil en
     * vertical) y `false` desde -dimensión. Debe llamarse ANTES de pedir
     * el bitmap; la consume el siguiente [setBitmap] con resetZoom = true
     * (animación de [SWIPE_IN_DURATION_MS] hasta la posición de ajuste).
     * Cambios por botones, teclas o saltador de páginas no llaman aquí y
     * entran sin animación, como siempre.
     */
    fun prepareEnterFromEdge(forward: Boolean) {
        cancelAnimation()
        pendingEnterForward = forward
    }

    /**
     * Descarta una entrada pendiente sin mover la página ni cancelar una
     * animación ya en curso. Para recolocar además la vista (p. ej. cuando
     * la página pedida no existe), usar [resetPosition].
     */
    fun clearPendingEnter() {
        pendingEnterForward = null
    }

    /**
     * Cancela cualquier animación y descarta la entrada pendiente, y
     * recoloca la página en su posición de ajuste ([fitAndCenter] con
     * zoom ~1, [clampPan] con zoom > 1). Si la página estaba desplazada
     * (p. ej. acababa de salir animada en la primera/última página), el
     * regreso se anima con [SWIPE_BACK_DURATION_MS]; si ya estaba en su
     * sitio, no se nota nada.
     */
    fun resetPosition() {
        val fromX = offsetX
        val fromY = offsetY
        cancelAnimation()
        pendingEnterForward = null
        swipeState = SwipeGestureState.NONE
        isPanning = false
        restoreAfterSwipe()
        val toX = offsetX
        val toY = offsetY
        if (Math.abs(toX - fromX) < 1f && Math.abs(toY - fromY) < 1f) {
            invalidate()
            return
        }
        startOffsetAnimation(
            fromX = fromX,
            fromY = fromY,
            toX = toX,
            toY = toY,
            durationMs = SWIPE_BACK_DURATION_MS,
            interpolator = swipeBackInterpolator,
            onEnd = null
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // La vista ocupa todo lo que el padre le dé (match_parent en el layout).
        val desiredWidth = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        val desiredHeight = resolveSize(suggestedMinimumHeight, heightMeasureSpec)
        setMeasuredDimension(desiredWidth, desiredHeight)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Un cambio de tamaño (rotación, barras del sistema) a media
        // animación de deslizamiento la cancela: las animaciones solo
        // ocurren con zoom ~1, así que recolocar con el ajuste actual (ya
        // con el tamaño nuevo) deja la página coherente sin arrastrar el
        // offset intermedio al cálculo de conservar el centro de abajo.
        if (animator != null || animatingSwipe) {
            cancelAnimation()
            pendingEnterForward = null
            swipeState = SwipeGestureState.NONE
            isPanning = false
            val currentBitmap = bitmap
            if (currentBitmap != null && !currentBitmap.isRecycled) {
                restoreAfterSwipe()
            }
            invalidate()
            onSizeChangedListener?.invoke(w, h)
            return
        }
        val current = bitmap
        if (current != null && !current.isRecycled && oldw > 0 && oldh > 0 &&
            current.width > 0 && current.height > 0
        ) {
            // Rotación o cambio de tamaño: mantener el mismo punto del contenido
            // y el mismo zoom relativo bajo el centro del área útil, con la
            // nueva escala base (modo e inset actuales).
            val oldViewportH = (oldh - bottomInsetPx).coerceAtLeast(1)
            val newViewportH = (h - bottomInsetPx).coerceAtLeast(1)
            val oldAbsoluteScale = baseScale(current, oldw, oldViewportH) * zoom
            if (oldAbsoluteScale > 0f) {
                val centerContentX = (oldw / 2f - offsetX) / oldAbsoluteScale
                val centerContentY = (oldViewportH / 2f - offsetY) / oldAbsoluteScale

                val newAbsoluteScale = baseScale(current, w, newViewportH) * zoom
                offsetX = w / 2f - centerContentX * newAbsoluteScale
                offsetY = newViewportH / 2f - centerContentY * newAbsoluteScale
            }
            clampPan()
        } else if (current != null) {
            fitAndCenter()
        }
        onSizeChangedListener?.invoke(w, h)
    }

    override fun onDetachedFromWindow() {
        // Sin ventana no hay animación que seguir: cancelar sin callback
        // de fin para que no se pida una página ya desvinculada.
        cancelAnimation()
        pendingEnterForward = null
        swipeState = SwipeGestureState.NONE
        isPanning = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // El fondo oscuro llena toda la vista; la página va en 0..viewportHeight.
        canvas.drawColor(backgroundColor)

        val current = bitmap ?: return
        if (current.isRecycled || width == 0 || height == 0) return

        val base = baseScale(current, width, viewportHeightPx())
        if (base <= 0f) return
        val absoluteScale = base * zoom
        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(absoluteScale, absoluteScale)
        canvas.drawBitmap(current, 0f, 0f, paint)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Durante una animación de deslizamiento (salida, entrada o
        // retroceso) los toques se consumen sin procesar: ni swipe/pan,
        // ni pinch, ni toque simple/doble (ni siquiera llegan a los
        // detectores, así que ningún callback puede dispararse a medias).
        if (animatingSwipe) return true
        if (bitmap == null) return super.onTouchEvent(event)

        // El pinch y el doble toque se procesan aparte; el arrastre, aquí.
        // El GestureDetector solo confirma el toque simple si el dedo no se
        // ha movido más allá del touchSlop, así que un deslizamiento o un
        // pan nunca alternan la barra (comprobado: al superar el slop el
        // detector pasa a scroll y no dispara onSingleTapConfirmed).
        scaleGestureDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        // Si el pinch ya está en curso, cualquier paginación en curso se
        // cancela, la página se recoloca y manda el pan/pinch normal.
        if (scaleGestureDetector.isInProgress &&
            swipeState == SwipeGestureState.PAGING
        ) {
            cancelAnimation()
            restoreAfterSwipe()
            swipeState = SwipeGestureState.NONE
            isPanning = false
            invalidate()
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                swipeStartX = event.x
                swipeStartY = event.y
                swipeBaseOffsetX = offsetX
                swipeBaseOffsetY = offsetY
                // Con zoom ~1 el eje se decide al superar el touchSlop;
                // con zoom > 1 el arrastre es pan desde el primer movimiento.
                swipeState = if (zoom <= 1.0001f) {
                    SwipeGestureState.UNDECIDED
                } else {
                    SwipeGestureState.PANNING
                }
                isPanning = true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Empieza un pinch: se cancela cualquier animación o
                // paginación en curso (la página se recoloca al instante,
                // sin animación de retroceso, para que el pinch mande) y
                // el arrastre deja de aplicar para no saltar.
                cancelAnimation()
                pendingEnterForward = null
                if (swipeState == SwipeGestureState.PAGING) {
                    restoreAfterSwipe()
                    invalidate()
                }
                swipeState = SwipeGestureState.NONE
                isPanning = false
                lastTouchX = event.getX(0)
                lastTouchY = event.getY(0)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleGestureDetector.isInProgress && event.pointerCount == 1) {
                    when (swipeState) {
                        SwipeGestureState.UNDECIDED -> {
                            val totalDx = event.x - swipeStartX
                            val totalDy = event.y - swipeStartY
                            val beyondSlop = Math.max(
                                Math.abs(totalDx), Math.abs(totalDy)
                            ) > touchSlopPx
                            if (beyondSlop) {
                                val horizontalDominant =
                                    Math.abs(totalDx) >= Math.abs(totalDy)
                                val dominantIsSwipeAxis = if (swipeHorizontal) {
                                    horizontalDominant
                                } else {
                                    !horizontalDominant
                                }
                                val axisDelta = if (horizontalDominant) totalDx else totalDy
                                if (dominantIsSwipeAxis &&
                                    !canPanInDirection(horizontalDominant, axisDelta)
                                ) {
                                    swipeState = SwipeGestureState.PAGING
                                    isPanning = false
                                    applySwipePagingOffset(totalDx, totalDy)
                                    invalidate()
                                } else {
                                    // Arrastre en el otro eje, o página que aún
                                    // se puede desplazar en la dirección del
                                    // gesto: pan normal, igual que con zoom > 1.
                                    swipeState = SwipeGestureState.PANNING
                                    isPanning = true
                                    applyPanDelta(
                                        event.x - lastTouchX,
                                        event.y - lastTouchY
                                    )
                                }
                            }
                            // Sin decidir todavía: la página no se mueve.
                        }
                        SwipeGestureState.PAGING -> {
                            applySwipePagingOffset(
                                event.x - swipeStartX,
                                event.y - swipeStartY
                            )
                            invalidate()
                        }
                        SwipeGestureState.PANNING, SwipeGestureState.NONE -> {
                            if (isPanning) {
                                applyPanDelta(
                                    event.x - lastTouchX,
                                    event.y - lastTouchY
                                )
                            }
                        }
                    }
                }
                lastTouchX = event.x
                lastTouchY = event.y
            }
            MotionEvent.ACTION_UP -> {
                if (swipeState == SwipeGestureState.PAGING) {
                    val axisDelta = if (swipeHorizontal) {
                        event.x - swipeStartX
                    } else {
                        event.y - swipeStartY
                    }
                    // En vertical la dimensión es el área útil (sin la
                    // barra inferior), igual que en el arrastre y la salida.
                    val axisDimension = if (swipeHorizontal) {
                        width.toFloat()
                    } else {
                        viewportHeightPx().toFloat()
                    }
                    val threshold = Math.max(
                        2f * touchSlopPx,
                        axisDimension * SWIPE_THRESHOLD_FRACTION
                    )
                    val shouldChangePage = Math.abs(axisDelta) >= threshold
                    val forward = axisDelta < 0f
                    swipeState = SwipeGestureState.NONE
                    isPanning = false
                    if (shouldChangePage) {
                        // Salida animada: el listener solo se avisa al
                        // terminar (y ahí decide la página nueva o, en
                        // primera/última, recolocar con resetPosition).
                        startSwipeOutAnimation(forward)
                    } else {
                        // Sin cambio de página: retroceso animado al ajuste.
                        animateSnapBackToRestPosition()
                    }
                } else {
                    swipeState = SwipeGestureState.NONE
                    isPanning = false
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                // Igual que soltar sin cambio de página: retroceso animado
                // a la posición de ajuste y nada más (sin listener).
                if (swipeState == SwipeGestureState.PAGING) {
                    swipeState = SwipeGestureState.NONE
                    isPanning = false
                    animateSnapBackToRestPosition()
                } else {
                    swipeState = SwipeGestureState.NONE
                    isPanning = false
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Al levantar un dedo del pinch, recolocar el origen del arrastre
                // en el dedo restante para que la página no dé un salto.
                val remainingIndex = if (event.actionIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    lastTouchX = event.getX(remainingIndex)
                    lastTouchY = event.getY(remainingIndex)
                }
                isPanning = event.pointerCount > 1
                // Con el dedo restante no se reanuda la paginación: pan normal.
                swipeState = SwipeGestureState.PANNING
            }
        }
        return true
    }

    /** Pan normal de un gesto: desplaza y limita según [clampPan]. */
    private fun applyPanDelta(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        offsetX += dx
        offsetY += dy
        clampPan()
        invalidate()
    }

    /**
     * True si arrastrar [delta] px en ese eje todavía desplaza la página en
     * esa dirección (queda contenido más allá del borde). En el borde del
     * contenido devuelve false: ahí el deslizamiento pasa a cambiar de
     * página, de modo que se puede paginar sin alejar el zoom.
     */
    private fun canPanInDirection(horizontal: Boolean, delta: Float): Boolean {
        val current = bitmap ?: return false
        if (delta == 0f || current.isRecycled || width == 0 || height == 0 ||
            current.width <= 0 || current.height <= 0
        ) {
            return false
        }
        val absoluteScale = baseScale(current, width, viewportHeightPx()) * zoom
        if (absoluteScale <= 0f) return false
        return if (horizontal) {
            val scaledWidth = current.width * absoluteScale
            if (scaledWidth <= width) {
                false
            } else if (delta > 0f) {
                // Arrastrar a la derecha: mueve el contenido hacia 0.
                offsetX < -0.5f
            } else {
                offsetX > width - scaledWidth + 0.5f
            }
        } else {
            val viewportH = viewportHeightPx()
            val scaledHeight = current.height * absoluteScale
            if (scaledHeight <= viewportH) {
                false
            } else if (delta > 0f) {
                offsetY < -0.5f
            } else {
                offsetY > viewportH - scaledHeight + 0.5f
            }
        }
    }

    /**
     * Desplazamiento visual mientras se pagina deslizando: la página sigue
     * al dedo solo en el eje configurado, atenuada ([SWIPE_ATTENUATION]) y
     * con un tope ([SWIPE_MAX_FRACTION] de la dimensión de la vista). El
     * otro eje y el offset base quedan fijos, sin [clampPan] (el feedback
     * puede sacar la página de sus límites a propósito).
     */
    private fun applySwipePagingOffset(totalDx: Float, totalDy: Float) {
        if (swipeHorizontal) {
            val capPx = width.toFloat() * SWIPE_MAX_FRACTION
            val attenuated = (totalDx * SWIPE_ATTENUATION).coerceIn(-capPx, capPx)
            offsetX = swipeBaseOffsetX + attenuated
            offsetY = swipeBaseOffsetY
        } else {
            // El tope vertical se mide sobre el área útil (0..viewportHeight):
            // con la barra visible la página no debe seguir al dedo bajo ella.
            val capPx = viewportHeightPx().toFloat() * SWIPE_MAX_FRACTION
            val attenuated = (totalDy * SWIPE_ATTENUATION).coerceIn(-capPx, capPx)
            offsetX = swipeBaseOffsetX
            offsetY = swipeBaseOffsetY + attenuated
        }
    }

    /**
     * Recoloca la página tras un deslizamiento (confirmado, cancelado o
     * interrumpido por un pinch): con zoom ~1 vuelve al ajuste centrado
     * y con zoom > 1 solo se reaplica el límite de pan.
     */
    private fun restoreAfterSwipe() {
        if (zoom <= 1.0001f) {
            fitAndCenter()
        } else {
            clampPan()
        }
    }

    /**
     * Cancela la animación de deslizamiento en curso SIN disparar su callback
     * de fin: los oyentes se retiran antes de cancelar, así que no se pide
     * ninguna página por una cancelación programática.
     */
    private fun cancelAnimation() {
        val currentAnimator = animator
        if (currentAnimator != null) {
            currentAnimator.removeAllUpdateListeners()
            currentAnimator.removeAllListeners()
            currentAnimator.cancel()
        }
        animator = null
        animatingSwipe = false
    }

    /**
     * Anima el offset de la página linealmente de (fromX, fromY) a (toX, toY)
     * con la [interpolator] y la duración dadas. Al terminar de forma natural
     * limpia el estado y ejecuta [onEnd] (si lo hay); una cancelación posterior
     * no lo ejecuta ([cancelAnimation] ya limpia todo).
     * Mientras dura, [animatingSwipe] consume los gestos.
     */
    private fun startOffsetAnimation(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long,
        interpolator: TimeInterpolator,
        onEnd: (() -> Unit)?
    ) {
        // Una sola animación a la vez: la anterior se cancela sin su callback.
        cancelAnimation()
        offsetX = fromX
        offsetY = fromY
        invalidate()

        val valueAnimator = ValueAnimator.ofFloat(0f, 1f)
        valueAnimator.duration = Math.max(1L, durationMs)
        valueAnimator.interpolator = interpolator
        valueAnimator.addUpdateListener { animation ->
            val fraction = animation.animatedValue as Float
            offsetX = fromX + (toX - fromX) * fraction
            offsetY = fromY + (toY - fromY) * fraction
            invalidate()
        }
        valueAnimator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                // Solo la animación vigente limpia el estado y avisa: si se
                // canceló, cancelAnimation ya dejó animator a null.
                if (animator === animation) {
                    animator = null
                    animatingSwipe = false
                    onEnd?.invoke()
                }
            }
        })
        animator = valueAnimator
        animatingSwipe = true
        valueAnimator.start()
    }

    /**
     * Salida animada de la página actual en la dirección del gesto: al
     * terminar avisa a [onPageSwipeListener] para que decida la página nueva
     * (o recolocar en primera/última). Sin bitmap o sin ancho, fallback sin
     * animación: recoloca y avisa al momento.
     */
    private fun startSwipeOutAnimation(forward: Boolean) {
        val current = bitmap
        if (current == null || current.isRecycled || width == 0) {
            restoreAfterSwipe()
            invalidate()
            onPageSwipeListener?.invoke(forward)
            return
        }
        val toX: Float
        val toY: Float
        if (swipeHorizontal) {
            toX = if (forward) -width.toFloat() else width.toFloat()
            toY = offsetY
        } else {
            // En vertical se sale del área útil (0..viewportHeight), no de
            // la vista entera: la página no debe atravesar la barra inferior.
            toX = offsetX
            toY = if (forward) -viewportHeightPx().toFloat() else viewportHeightPx().toFloat()
        }
        startOffsetAnimation(
            fromX = offsetX,
            fromY = offsetY,
            toX = toX,
            toY = toY,
            durationMs = SWIPE_OUT_DURATION_MS,
            interpolator = swipeOutInterpolator
        ) {
            onPageSwipeListener?.invoke(forward)
        }
    }

    /**
     * Retroceso animado tras un deslizamiento sin cambio de página: vuelve
     * desde el offset actual a la posición de ajuste ([restoreAfterSwipe]).
     * Si ya estaba en su sitio, solo invalida.
     */
    private fun animateSnapBackToRestPosition() {
        val fromX = offsetX
        val fromY = offsetY
        restoreAfterSwipe()
        val toX = offsetX
        val toY = offsetY
        if (Math.abs(toX - fromX) < 1f && Math.abs(toY - fromY) < 1f) {
            invalidate()
            return
        }
        startOffsetAnimation(
            fromX = fromX,
            fromY = fromY,
            toX = toX,
            toY = toY,
            durationMs = SWIPE_BACK_DURATION_MS,
            interpolator = swipeBackInterpolator,
            onEnd = null
        )
    }

    /** Alto del área útil: altura total menos la barra inferior (mínimo 1). */
    private fun viewportHeightPx(): Int = (height - bottomInsetPx).coerceAtLeast(1)

    /**
     * Escala base según el modo, para un bitmap y un área útil dados (sin el
     * zoom). Devuelve 0 si aún no hay tamaño útil que permita escalar.
     */
    private fun baseScale(current: Bitmap, viewWidth: Int, viewportH: Int): Float {
        if (viewWidth <= 0 || viewportH <= 0 || current.width <= 0 || current.height <= 0) {
            return 0f
        }
        val widthScale = viewWidth.toFloat() / current.width.toFloat()
        val heightScale = viewportH.toFloat() / current.height.toFloat()
        return when (fitMode) {
            FitMode.WIDTH -> widthScale
            FitMode.HEIGHT -> heightScale
            FitMode.PAGE -> Math.min(widthScale, heightScale)
        }
    }

    /** Aplica un factor de escala (pinch) alrededor del punto focal indicado. */
    private fun applyZoomFactor(factor: Float, focusX: Float, focusY: Float) {
        if (factor == 1f) return
        applyZoomTo(zoom * factor, focusX, focusY)
        invalidate()
    }

    /**
     * Fija el zoom relativo manteniendo estable el punto del contenido que
     * hay bajo (focusX, focusY), usando la escala base del modo actual, y
     * luego limita el pan. El zoom objetivo se acota a 1..MAX_ZOOM.
     */
    private fun applyZoomTo(targetZoom: Float, focusX: Float, focusY: Float) {
        val current = bitmap ?: return
        if (width == 0 || height == 0 || current.width == 0 || current.height == 0) return

        val minZoom = minZoomFor(current, width, viewportHeightPx())
        val clampedZoom = targetZoom.coerceIn(minZoom, MAX_ZOOM)
        if (clampedZoom == zoom) return

        val base = baseScale(current, width, viewportHeightPx())
        if (base <= 0f) return
        val oldAbsoluteScale = base * zoom
        val newAbsoluteScale = base * clampedZoom

        // Contenido bajo el foco en píxeles del bitmap, antes del cambio.
        val contentX = (focusX - offsetX) / oldAbsoluteScale
        val contentY = (focusY - offsetY) / oldAbsoluteScale

        zoom = clampedZoom
        offsetX = focusX - contentX * newAbsoluteScale
        offsetY = focusY - contentY * newAbsoluteScale
        clampPan()
    }

    /**
     * Zoom mínimo relativo permitido: el que muestra la página entera
     * (escala de ajuste a la página) respecto a la escala base del modo.
     * En PAGE es 1; en WIDTH/HEIGHT puede ser menor (p. ej. en horizontal con
     * ajuste al ancho se puede alejar hasta ver la página completa).
     */
    private fun minZoomFor(current: Bitmap, viewWidth: Int, viewportH: Int): Float {
        if (viewWidth <= 0 || viewportH <= 0 ||
            current.width <= 0 || current.height <= 0
        ) {
            return MIN_ZOOM
        }
        val widthScale = viewWidth.toFloat() / current.width
        val heightScale = viewportH.toFloat() / current.height
        val pageScale = Math.min(widthScale, heightScale)
        val base = when (fitMode) {
            FitMode.WIDTH -> widthScale
            FitMode.HEIGHT -> heightScale
            FitMode.PAGE -> pageScale
        }
        if (base <= 0f || pageScale <= 0f) return MIN_ZOOM
        return (pageScale / base).coerceIn(MIN_ZOOM_OUT, 1f)
    }

    /**
     * Ajusta según el modo y centra en el área útil: horizontalmente si la
     * página escalada es más estrecha que la vista y verticalmente dentro de
     * 0..viewportHeight si es más baja que el área útil.
     */
    private fun fitAndCenter() {
        val current = bitmap ?: return
        if (width == 0 || height == 0 || current.width == 0 || current.height == 0 ||
            current.isRecycled
        ) {
            offsetX = 0f
            offsetY = 0f
            return
        }
        val viewportH = viewportHeightPx()
        val absoluteScale = baseScale(current, width, viewportH) * zoom
        val scaledWidth = current.width * absoluteScale
        val scaledHeight = current.height * absoluteScale
        offsetX = if (scaledWidth < width) (width - scaledWidth) / 2f else 0f
        offsetY = if (scaledHeight < viewportH) (viewportH - scaledHeight) / 2f else 0f
    }

    /**
     * Limita el arrastre: la página nunca deja huecos cuando es más grande que
     * el área útil, y se centra cuando es más pequeña. En vertical el área es
     * 0..viewportHeight, así que nunca queda bajo la barra inferior.
     */
    private fun clampPan() {
        val current = bitmap ?: return
        if (width == 0 || height == 0 || current.width == 0 || current.height == 0 ||
            current.isRecycled
        ) {
            return
        }

        val viewportH = viewportHeightPx()
        val absoluteScale = baseScale(current, width, viewportH) * zoom
        val scaledWidth = current.width * absoluteScale
        val scaledHeight = current.height * absoluteScale

        offsetX = if (scaledWidth <= width) {
            (width - scaledWidth) / 2f
        } else {
            offsetX.coerceIn(width - scaledWidth, 0f)
        }
        offsetY = if (scaledHeight <= viewportH) {
            (viewportH - scaledHeight) / 2f
        } else {
            offsetY.coerceIn(viewportH - scaledHeight, 0f)
        }
    }

    private fun notifyZoomChanged() {
        onZoomChangedListener?.invoke(zoom)
    }
}
