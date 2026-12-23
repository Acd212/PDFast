# PDFast

Lector minimalista de documentos para Android: PDF, cómics CBZ y EPUB.
Kotlin puro sobre el framework de Android, sin dependencias externas,
sin anuncios, sin telemetría y sin permisos de almacenamiento. El único uso
de red (INTERNET) es comprobar actualizaciones en el repositorio oficial.

## Funciones

- Biblioteca con carpetas elegidas por SAF, recientes, favoritos y vista
  de lista o de tarjetas con miniaturas.
- Lector de PDF con `PdfRenderer`: modos de ajuste (ancho, página, alto),
  zoom y paneo, paginación por gesto horizontal o vertical (configurable
  por documento), precarga de páginas vecinas y vista continua.
- Cómics CBZ (ZIP de imágenes) reutilizando el mismo lector.
- EPUB (sin DRM) por capítulos en un WebView, con índice.
- Barra de controles ocultable, pantalla completa inmersiva, saltador de
  páginas, compartir y eliminar archivos, y apertura del último documento
  recordada.
- Actualización desde la propia app: consulta la última release de
  https://github.com/Acd212/PDFast y descarga e instala su APK.

## Requisitos

- Android 6.0 o superior (API 23).
- JDK 17 o superior y Android SDK (compileSdk 35) para compilar.

Crea un `local.properties` con `sdk.dir=/ruta/a/tu/Android/Sdk`.

## Compilar

```bash
./gradlew assembleDebug
```

El APK se genera en `app/build/outputs/apk/debug/`.
