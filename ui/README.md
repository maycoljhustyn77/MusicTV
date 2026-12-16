Carpeta de Claude C (interfaz de la tele). Views puras; solo importa `com.musictv.core.api.*`. SIN COMPILAR todavía.

Para B / proyecto:
- Dependencias: `kotlinx-coroutines-android` y `com.google.zxing:core`. El núcleo se pide con `CoreProvider.get(applicationContext)`.
- Manifest: actividad `com.musictv.ui.MainActivity`, categoría LEANBACK_LAUNCHER, tema sin barra de título (`@android:style/Theme.Material.NoActionBar.Fullscreen`), horizontal.
- minSdk 24 o más. APK de prueba en "release" con R8.

Pendiente: carátulas (falta `ThumbCache`).

C3: cola, volumen, partes separadas (botón solo si `stemsAvailable`), límite de espacio, opciones al apretar OK, permiso de avisos en el primer play (una vez).
Reemplaza la pantalla provisional de B (`MainActivity.kt`). Sin dependencias nuevas. Sin reflexión (R8 sin problema).

C4 (sobre T1g, contrato v0.7): reproductor nuevo estilo YouTube Music: carátula a la izquierda; a la derecha 3 pestañas (SIGUIENTES / LETRA / RELACIONADAS, usa `core.related`), botones redondos con iconos dibujados, barra fina, foco rosa en todo, Inicio con tarjetas.
Carátula: la baja la propia UI (una sola, ≤360×360 en 16 bits, sin librerías) desde `track.thumbnailUrl`; si no hay, dibuja el planeta. Ya no hace falta `ThumbCache`.
Los avisos `NOT_READY` (guardar, emparejar) salen como "Esa función todavía no está lista.". SIN COMPILAR.

C5: miniaturas en todas las listas (buscar, guardadas, cola, relacionadas); los errores salen con su código entre paréntesis, p. ej. "No se pudo abrir ese video. (YT_FAILED)", y el error de reproducción se ve en rojo en el reproductor.

C6: la letra solo se muestra si su trackId es el de la canción que suena (con letras reales de B, T1h). Marca del medidor: UI-C6.
