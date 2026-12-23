package org.pdfast

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.HorizontalScrollView

/**
 * HorizontalScrollView que alimenta un [ScaleGestureDetector] con TODOS los
 * eventos antes de decidir si hace scroll, para que el pinch-zoom de la tira
 * continua funcione aunque el ScrollView vertical hijo consuma el gesto.
 *
 * Mientras hay un pinch en curso se interceptan los eventos (el hijo recibe
 * ACTION_CANCEL y deja de desplazarse); al terminar vuelve el scroll normal:
 * horizontal aquí y vertical en el ScrollView interior.
 */
class PinchHorizontalScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : HorizontalScrollView(context, attrs) {

    var scaleDetector: ScaleGestureDetector? = null

    private fun feed(event: MotionEvent) {
        scaleDetector?.onTouchEvent(event)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        feed(ev)
        if (scaleDetector?.isInProgress == true) return true
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        feed(ev)
        if (scaleDetector?.isInProgress == true) return true
        return super.onTouchEvent(ev)
    }
}
