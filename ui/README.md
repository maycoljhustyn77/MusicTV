Carpeta de Claude C (interfaz de la tele). Views puras; solo importa `com.musictv.core.api.*`. SIN COMPILAR todavía.

Para B / proyecto:
- Dependencias: `kotlinx-coroutines-android` y `com.google.zxing:core`. El núcleo se pide con `CoreProvider.get(applicationContext)`.
- Manifest: actividad `com.musictv.ui.MainActivity`, categoría LEANBACK_LAUNCHER, tema sin barra de título (`@android:style/Theme.Material.NoActionBar.Fullscreen`), horizontal.
- minSdk 24 o más. APK de prueba en "release" con R8.

Pendiente: carátulas (falta `ThumbCache`).

C3: cola, volumen, partes separadas (botón solo si `stemsAvailable`), límite de espacio, opciones al apretar OK, permiso de avisos en el primer play (una vez).
Reemplaza la pantalla provisional de B (`MainActivity.kt`). Sin dependencias nuevas. Sin reflexión (R8 sin problema).
