package org.pdfast

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Un PDF reciente de la biblioteca: URI persistida y nombre visible. */
data class RecentPdf(val uri: String, val name: String)

/** Un PDF favorito de la biblioteca: URI persistida y nombre visible. */
data class FavoritePdf(val uri: String, val name: String)

/**
 * Persistencia mínima con SharedPreferences: último PDF abierto, página, zoom,
 * modo de ajuste, orientación del deslizamiento para pasar página, pantalla
 * completa en lectura y, desde la biblioteca, carpetas añadidas, PDFs
 * recientes y favoritos, modo de visualización de la biblioteca y orientación
 * de deslizamiento por PDF.
 * Sin dependencias (solo org.json del framework). Valores por defecto:
 * página 0, zoom 1, modo WIDTH (ajuste al ancho) y deslizamiento HORIZONTAL.
 * Las preferencias de UI (modo de vista de la biblioteca, favoritos,
 * orientación por PDF, [swipeOrientation] global heredada y pantalla
 * completa) NO las borran [clear] ni [clearLastDocument].
 */
class Prefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** URI del último PDF abierto (con permiso persistente), o null si no hay ninguno. */
    var lastUri: String?
        get() = prefs.getString(KEY_LAST_URI, null)
        set(value) {
            val editor = prefs.edit()
            if (value == null) {
                editor.remove(KEY_LAST_URI)
            } else {
                editor.putString(KEY_LAST_URI, value)
            }
            editor.apply()
        }

    /** Última página leída (0-based). */
    var lastPage: Int
        get() = prefs.getInt(KEY_LAST_PAGE, 0)
        set(value) {
            prefs.edit().putInt(KEY_LAST_PAGE, value).apply()
        }

    /**
     * Último zoom relativo a la escala base del modo de ajuste guardado,
     * entre [MIN_ZOOM] (puede alejarse por debajo de 1 hasta ver la página
     * entera según el modo) y [MAX_ZOOM].
     */
    var lastZoom: Float
        get() = prefs.getFloat(KEY_LAST_ZOOM, DEFAULT_ZOOM)
            .coerceIn(MIN_ZOOM, MAX_ZOOM)
        set(value) {
            prefs.edit().putFloat(KEY_LAST_ZOOM, value.coerceIn(MIN_ZOOM, MAX_ZOOM)).apply()
        }

    /**
     * Modo de ajuste de página guardado: "WIDTH", "PAGE" o "HEIGHT".
     * Un valor inválido (o ausente) se lee como "WIDTH".
     */
    var lastFitMode: String
        get() = validatedFitMode(prefs.getString(KEY_LAST_FIT_MODE, null))
        set(value) {
            prefs.edit().putString(KEY_LAST_FIT_MODE, validatedFitMode(value)).apply()
        }

    /**
     * Orientación para pasar página deslizando sobre la página (zoom ~1):
     * "HORIZONTAL" (izquierda/derecha, por defecto) o "VERTICAL"
     * (arriba/abajo). Un valor inválido o ausente se lee como "HORIZONTAL".
     * Es una preferencia de UI: [clear] / [clearLastDocument] no la borran.
     * Se conserva como valor por defecto global heredado: [swipeOrientationFor]
     * la devuelve cuando un PDF no tiene orientación propia guardada.
     */
    var swipeOrientation: String
        get() = validatedSwipeOrientation(prefs.getString(KEY_SWIPE_ORIENTATION, null))
        set(value) {
            prefs.edit()
                .putString(KEY_SWIPE_ORIENTATION, validatedSwipeOrientation(value))
                .apply()
        }

    /**
     * Pantalla completa (barras del sistema ocultas) mientras se lee, por
     * defecto false. Es una preferencia de UI: [clear] / [clearLastDocument]
     * no la borran, y volver a la biblioteca no la desactiva (solo deja de
     * aplicarse hasta el próximo documento en lectura).
     */
    var fullscreenReading: Boolean
        get() = prefs.getBoolean(KEY_FULLSCREEN_READING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FULLSCREEN_READING, value).apply()
        }

    /**
     * Tema de la app: [THEME_DARK] (por defecto) o [THEME_LIGHT].
     * Es una preferencia de UI: [clear] / [clearLastDocument] no la borran.
     * El cambio se aplica al recrear la actividad (MainActivity).
     */
    var themeMode: String
        get() = validatedThemeMode(prefs.getString(KEY_THEME_MODE, null))
        set(value) {
            prefs.edit().putString(KEY_THEME_MODE, validatedThemeMode(value)).apply()
        }

    /**
     * Color de acento elegido: uno de [ACCENT_COLORS] ([ACCENT_AMBER] por
     * defecto). Igual que [themeMode], es preferencia de UI y no la borran
     * [clear] ni [clearLastDocument].
     */
    var accentColor: String
        get() = validatedAccentColor(prefs.getString(KEY_ACCENT_COLOR, null))
        set(value) {
            prefs.edit().putString(KEY_ACCENT_COLOR, validatedAccentColor(value)).apply()
        }

    /**
     * Modo de visualización de la biblioteca: "LIST" (lista, por defecto) o
     * "CARDS" (tarjetas). Un valor inválido o ausente se lee como "LIST".
     * Es una preferencia de UI: [clear] / [clearLastDocument] no la borran.
     */
    var libraryViewMode: String
        get() = validatedViewMode(prefs.getString(KEY_LIBRARY_VIEW_MODE, null))
        set(value) {
            prefs.edit()
                .putString(KEY_LIBRARY_VIEW_MODE, validatedViewMode(value))
                .apply()
        }

    /**
     * Modo de visualización en lectura: una página ([READING_MODE_PAGE]) o
     * scroll continuo ([READING_MODE_CONTINUOUS]). Se recuerda entre
     * documentos; cualquier valor desconocido cae al modo de una página.
     */
    var readingViewMode: String
        get() {
            val raw = prefs.getString(KEY_READING_VIEW_MODE, null)
            return if (raw?.trim()?.equals(READING_MODE_CONTINUOUS, ignoreCase = true) == true) {
                READING_MODE_CONTINUOUS
            } else {
                READING_MODE_PAGE
            }
        }
        set(value) {
            prefs.edit()
                .putString(
                    KEY_READING_VIEW_MODE,
                    if (value.trim().equals(READING_MODE_CONTINUOUS, ignoreCase = true)) {
                        READING_MODE_CONTINUOUS
                    } else {
                        READING_MODE_PAGE
                    }
                )
                .apply()
        }

    /**
     * URIs de árbol (ACTION_OPEN_DOCUMENT_TREE) añadidas a la biblioteca, en
     * orden de añadido y sin duplicados. JSON corrupto -> lista vacía.
     */
    var libraryFolders: List<String>
        get() {
            val raw = prefs.getString(KEY_LIBRARY_FOLDERS, null) ?: return emptyList()
            return try {
                val array = JSONArray(raw)
                val result = mutableListOf<String>()
                for (i in 0 until array.length()) {
                    val uri = array.optString(i).trim()
                    if (uri.isNotEmpty() && uri !in result) {
                        result.add(uri)
                    }
                }
                result
            } catch (e: Exception) {
                emptyList()
            }
        }
        set(value) {
            val deduped = value.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val array = JSONArray()
            for (uri in deduped) {
                array.put(uri)
            }
            prefs.edit().putString(KEY_LIBRARY_FOLDERS, array.toString()).apply()
        }

    /**
     * PDFs recientes (máx. [MAX_RECENT_PDFS], el más reciente primero).
     * JSON corrupto -> lista vacía.
     */
    var recentPdfs: List<RecentPdf>
        get() {
            val raw = prefs.getString(KEY_RECENT_PDFS, null) ?: return emptyList()
            return try {
                val array = JSONArray(raw)
                val result = mutableListOf<RecentPdf>()
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val uri = obj.optString("uri").trim()
                    if (uri.isEmpty() || result.any { it.uri == uri }) continue
                    val name = obj.optString("name").trim().ifEmpty { uri }
                    result.add(RecentPdf(uri, name))
                    if (result.size >= MAX_RECENT_PDFS) break
                }
                result
            } catch (e: Exception) {
                emptyList()
            }
        }
        set(value) {
            val normalized = mutableListOf<RecentPdf>()
            for (recent in value) {
                val uri = recent.uri.trim()
                if (uri.isEmpty() || normalized.any { it.uri == uri }) continue
                val name = recent.name.trim().ifEmpty { uri }
                normalized.add(RecentPdf(uri, name))
                if (normalized.size >= MAX_RECENT_PDFS) break
            }
            val array = JSONArray()
            for (recent in normalized) {
                val obj = JSONObject()
                obj.put("uri", recent.uri)
                obj.put("name", recent.name)
                array.put(obj)
            }
            prefs.edit().putString(KEY_RECENT_PDFS, array.toString()).apply()
        }

    /**
     * PDFs favoritos (máx. [MAX_FAVORITE_PDFS], el más nuevo primero).
     * JSON corrupto -> lista vacía. Es una preferencia de UI: [clear] /
     * [clearLastDocument] no la borran.
     */
    var favoritePdfs: List<FavoritePdf>
        get() {
            val raw = prefs.getString(KEY_FAVORITE_PDFS, null) ?: return emptyList()
            return try {
                val array = JSONArray(raw)
                val result = mutableListOf<FavoritePdf>()
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val uri = obj.optString("uri").trim()
                    if (uri.isEmpty() || result.any { it.uri == uri }) continue
                    val name = obj.optString("name").trim().ifEmpty { uri }
                    result.add(FavoritePdf(uri, name))
                    if (result.size >= MAX_FAVORITE_PDFS) break
                }
                result
            } catch (e: Exception) {
                emptyList()
            }
        }
        set(value) {
            val normalized = mutableListOf<FavoritePdf>()
            for (favorite in value) {
                val uri = favorite.uri.trim()
                if (uri.isEmpty() || normalized.any { it.uri == uri }) continue
                val name = favorite.name.trim().ifEmpty { uri }
                normalized.add(FavoritePdf(uri, name))
                if (normalized.size >= MAX_FAVORITE_PDFS) break
            }
            val array = JSONArray()
            for (favorite in normalized) {
                val obj = JSONObject()
                obj.put("uri", favorite.uri)
                obj.put("name", favorite.name)
                array.put(obj)
            }
            prefs.edit().putString(KEY_FAVORITE_PDFS, array.toString()).apply()
        }

    /** Añade una carpeta a la biblioteca. False si ya estaba (no se duplica). */
    fun addLibraryFolder(uri: String): Boolean {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return false
        val current = libraryFolders
        if (trimmed in current) return false
        libraryFolders = current + trimmed
        return true
    }

    /** Quita una carpeta de la biblioteca (sin tocar recientes ni último PDF). */
    fun removeLibraryFolder(uri: String) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return
        libraryFolders = libraryFolders.filter { it != trimmed }
    }

    /** Pone un PDF al principio de recientes, sin duplicar y recortando a 8. */
    fun addRecentPdf(uri: String, name: String) {
        val trimmedUri = uri.trim()
        if (trimmedUri.isEmpty()) return
        val trimmedName = name.trim().ifEmpty { trimmedUri }
        val rest = recentPdfs.filter { it.uri != trimmedUri }
        recentPdfs = (listOf(RecentPdf(trimmedUri, trimmedName)) + rest).take(MAX_RECENT_PDFS)
    }

    /** Quita un PDF de recientes (no borra el archivo ni la carpeta). */
    fun removeRecentPdf(uri: String) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return
        recentPdfs = recentPdfs.filter { it.uri != trimmed }
    }

    /** True si el PDF indicado está entre los favoritos. */
    fun isFavorite(uri: String): Boolean {
        val trimmedUri = uri.trim()
        if (trimmedUri.isEmpty()) return false
        return favoritePdfs.any { it.uri == trimmedUri }
    }

    /**
     * Pone un PDF al principio de favoritos, sin duplicar (actualiza el
     * nombre y lo deja al principio si ya estaba), recortando a
     * [MAX_FAVORITE_PDFS].
     */
    fun addFavoritePdf(uri: String, name: String) {
        val trimmedUri = uri.trim()
        if (trimmedUri.isEmpty()) return
        val trimmedName = name.trim().ifEmpty { trimmedUri }
        val rest = favoritePdfs.filter { it.uri != trimmedUri }
        favoritePdfs = (listOf(FavoritePdf(trimmedUri, trimmedName)) + rest)
            .take(MAX_FAVORITE_PDFS)
    }

    /** Quita un PDF de favoritos (no borra el archivo ni la carpeta). */
    fun removeFavoritePdf(uri: String) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return
        favoritePdfs = favoritePdfs.filter { it.uri != trimmed }
    }

    /**
     * Alterna el estado de favorito: si lo era lo quita y devuelve false;
     * si no lo era lo añade (al principio) y devuelve true.
     */
    fun toggleFavoritePdf(uri: String, name: String): Boolean {
        val trimmedUri = uri.trim()
        if (trimmedUri.isEmpty()) return false
        return if (isFavorite(trimmedUri)) {
            removeFavoritePdf(trimmedUri)
            false
        } else {
            addFavoritePdf(trimmedUri, name)
            true
        }
    }

    /**
     * Orientación de deslizamiento PARA ESE PDF: "HORIZONTAL" o "VERTICAL".
     * Si el PDF no tiene orientación propia guardada, devuelve el valor de
     * la preferencia global heredada [swipeOrientation] (que ya no cambiará
     * la UI, pero se conserva como valor por defecto para PDFs nuevos).
     * JSON corrupto o URI ausente -> [swipeOrientation].
     */
    fun swipeOrientationFor(uri: String): String {
        val trimmedUri = uri.trim()
        if (trimmedUri.isEmpty()) return swipeOrientation
        val map = swipeOrientationByUriMap()
        if (!map.has(trimmedUri)) return swipeOrientation
        return validatedSwipeOrientation(map.optString(trimmedUri, ""))
    }

    /**
     * Guarda la orientación de deslizamiento propia de ESE PDF (normalizada
     * a "HORIZONTAL"/"VERTICAL"), sin tocar la preferencia global
     * [swipeOrientation]. Ignora URIs vacíos. [clear] /
     * [clearLastDocument] no borran este mapa.
     */
    fun setSwipeOrientationFor(uri: String, value: String) {
        val trimmedUri = uri.trim()
        if (trimmedUri.isEmpty()) return
        val map = swipeOrientationByUriMap()
        map.put(trimmedUri, validatedSwipeOrientation(value))
        prefs.edit().putString(KEY_SWIPE_ORIENTATION_BY_URI, map.toString()).apply()
    }

    // Mapa uri -> orientación de deslizamiento. JSON corrupto -> mapa vacío.
    private fun swipeOrientationByUriMap(): JSONObject {
        val raw = prefs.getString(KEY_SWIPE_ORIENTATION_BY_URI, null)
            ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            JSONObject()
        }
    }

    // Normaliza un modo guardado/recibido: solo se aceptan los tres modos.
    private fun validatedFitMode(value: String?): String = when (value) {
        "WIDTH" -> "WIDTH"
        "PAGE" -> "PAGE"
        "HEIGHT" -> "HEIGHT"
        else -> DEFAULT_FIT_MODE
    }

    // Normaliza la orientación de deslizamiento: solo HORIZONTAL/VERTICAL.
    // Acepta mayúsculas/minúsculas y espacios; cualquier otro valor (o null)
    // se lee como HORIZONTAL, el valor por defecto.
    private fun validatedSwipeOrientation(value: String?): String {
        val normalized = value?.trim() ?: return SWIPE_HORIZONTAL
        return if (normalized.equals(SWIPE_VERTICAL, ignoreCase = true)) {
            SWIPE_VERTICAL
        } else {
            SWIPE_HORIZONTAL
        }
    }

    // Normaliza el tema: solo DARK/LIGHT; cualquier otro valor cae a DARK.
    private fun validatedThemeMode(value: String?): String {
        val normalized = value?.trim() ?: return THEME_DARK
        return if (normalized.equals(THEME_LIGHT, ignoreCase = true)) {
            THEME_LIGHT
        } else {
            THEME_DARK
        }
    }

    // Normaliza el acento: debe ser uno de ACCENT_COLORS; si no, AMBER.
    private fun validatedAccentColor(value: String?): String {
        val normalized = value?.trim()?.uppercase(java.util.Locale.ROOT)
            ?: return ACCENT_AMBER
        return ACCENT_COLORS.firstOrNull { it == normalized } ?: ACCENT_AMBER
    }

    // Normaliza el modo de vista de la biblioteca: solo LIST/CARDS.
    // Acepta mayúsculas/minúsculas y espacios; cualquier otro valor (o null)
    // se lee como LIST, el valor por defecto.
    private fun validatedViewMode(value: String?): String {
        val normalized = value?.trim() ?: return DEFAULT_VIEW_MODE
        return if (normalized.equals(VIEW_MODE_CARDS, ignoreCase = true)) {
            VIEW_MODE_CARDS
        } else {
            VIEW_MODE_LIST
        }
    }

    /**
     * Olvida solo el documento actual: lastUri/lastPage/lastZoom.
     * Conserva biblioteca, recientes, favoritos, modo de ajuste, orientación
     * de deslizamiento (global y por PDF, ver [swipeOrientationFor]), modo
     * de visualización de la biblioteca ([libraryViewMode]) y pantalla
     * completa en lectura (preferencias de UI).
     */
    fun clearLastDocument() {
        lastUri = null
        lastPage = 0
        lastZoom = DEFAULT_ZOOM
    }

    /**
     * Borra el estado del documento recordado (p. ej. cuando el PDF ya no se
     * puede abrir). Equivale a [clearLastDocument]: a propósito NO borra
     * libraryFolders, recentPdfs, favoritePdfs, lastFitMode, swipeOrientation,
     * la orientación por PDF ([swipeOrientationFor]), libraryViewMode,
     * readingViewMode ni fullscreenReading.
     */
    fun clear() {
        clearLastDocument()
    }

    companion object {
        private const val PREFS_NAME = "pdfast"
        private const val KEY_LAST_URI = "last_uri"
        private const val KEY_LAST_PAGE = "last_page"
        private const val KEY_LAST_ZOOM = "last_zoom"
        private const val KEY_LAST_FIT_MODE = "last_fit_mode"
        private const val KEY_SWIPE_ORIENTATION = "swipe_orientation"
        private const val KEY_FULLSCREEN_READING = "fullscreen_reading"
        private const val KEY_LIBRARY_FOLDERS = "library_folders"
        private const val KEY_RECENT_PDFS = "recent_pdfs"
        private const val KEY_FAVORITE_PDFS = "favorite_pdfs"
        private const val KEY_LIBRARY_VIEW_MODE = "library_view_mode"
        private const val KEY_READING_VIEW_MODE = "reading_view_mode"
        private const val KEY_SWIPE_ORIENTATION_BY_URI = "swipe_orientation_by_uri"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_ACCENT_COLOR = "accent_color"

        const val MIN_ZOOM = 0.05f
        const val MAX_ZOOM = 4f
        const val DEFAULT_ZOOM = 1f
        const val DEFAULT_FIT_MODE = "WIDTH"
        const val SWIPE_HORIZONTAL = "HORIZONTAL"
        const val SWIPE_VERTICAL = "VERTICAL"
        const val DEFAULT_SWIPE_ORIENTATION = SWIPE_HORIZONTAL
        const val VIEW_MODE_LIST = "LIST"
        const val VIEW_MODE_CARDS = "CARDS"
        const val DEFAULT_VIEW_MODE = VIEW_MODE_LIST
        const val MAX_RECENT_PDFS = 8
        const val MAX_FAVORITE_PDFS = 100
        const val READING_MODE_PAGE = "PAGE"
        const val READING_MODE_CONTINUOUS = "CONTINUOUS"

        // Tema y acento de la interfaz (ver MainActivity.applyThemeFromPrefs).
        const val THEME_DARK = "DARK"
        const val THEME_LIGHT = "LIGHT"
        const val ACCENT_AMBER = "AMBER"
        const val ACCENT_BLUE = "BLUE"
        const val ACCENT_GREEN = "GREEN"
        const val ACCENT_ROSE = "ROSE"
        const val ACCENT_VIOLET = "VIOLET"
        const val ACCENT_TEAL = "TEAL"
        val ACCENT_COLORS = listOf(
            ACCENT_AMBER, ACCENT_BLUE, ACCENT_GREEN, ACCENT_ROSE, ACCENT_VIOLET, ACCENT_TEAL
        )
    }
}
