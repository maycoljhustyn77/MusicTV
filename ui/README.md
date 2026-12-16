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

C7: letra de tamaño fijo (las largas bajan de renglón), sin tiempos baja repartida con la canción, reloj propio que se acerca poco a poco (RelojLetra), línea actual con histéresis, redibujo al ritmo de la pantalla; con el foco en la letra: OK cambia el color (5 modos), ◀ ▶ ajusta la sincronía (guardado). Pestañas: se eligen con OK. Barra de tiempo con foco: ◀ ▶ adelanta/atrasa (5 s, 15 s si se mantiene). Atrás en el inicio pregunta y al repetir cierra y detiene todo. Meteoros encima de todo, más largos y se reintentan a los 60 s. Inicio con tarjetas con iconos. Marca: UI-C7.

C8 (sobre T1i, contrato v0.9): botón "Descargar" junto a Vol −/Vol + (cambia a "Bajando N%" y "Guardada ✓"; al pulsarlo ya guardada/bajando ofrece borrar/cancelar). Dúos: cada cantante (agent) con su color (el primero usa el color elegido); los coros (bg) no son la línea actual. Marca: UI-C8.
C8b: se reparó Vistas.kt (corte mal hecho en C7/C8); compilado con compilador de Kotlin y android.jar 34 (con piezas de mentira para coroutines/zxing/CoreProvider).
