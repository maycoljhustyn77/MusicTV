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
C10 (sobre T1kcel, contrato v0.11): portadas con core.cover (sin descargas propias; recorte cuadrado), '· video' en los que no son de YouTube Music, la búsqueda se queda hasta que pulses Borrar, Atrás desde el reproductor vuelve a donde estabas, medidor abajo a la izquierda con 'estado hace Ns' y errores de pantalla, botones Sinc − / Sinc + dentro de la letra. Marca: UI-C10.
C10b: el medidor suma e/r/b (estados recibidos / refrescos de pantalla / ciclos de la barra) para ver cuál se detiene cuando se queda quieto.
C11: se repuso onStart (se había borrado por error en C7: sin él no arrancaban la barra de tiempo, el volumen, el medidor ni los meteoros); Relacionadas = solo canciones de YouTube Music (búsqueda por artista). Marca: UI-C11.
C12: letra nueva: cada cantante a su lado (v1/M izquierda, v2/F derecha, sin cantante al centro), coros pintados y más chicos, si dos líneas suenan a la vez se ven las dos, brillito en lo cantado, letra sin tiempos que se mueve a mano (OK en LETRA para entrar, ▲▼, Atrás para salir). Marca: UI-C12.
C13 (sobre T1nice, contrato v0.14): botón Fuentes en la pestaña LETRA (abajo a la derecha): consulta todas las fuentes y deja elegir; solo salen las que tienen la canción, ordenadas palabra, línea, sin tiempos; ✓ marca la que está cargada. Marca: UI-C13.
C13b: los coros (y cualquier línea cuyas palabras vengan sin espacio) ya no salen pegados: la UI les pone el espacio. Marca: UI-C13b.
C14 (sobre T1o, contrato v0.15): Fuentes y Sinc −/+ ahora van en una fila DEBAJO del cuadro de la letra (se llega con ▼); la letra ya no usa ◀ ▶; el brillo solo en la palabra que se canta; el medidor de memoria va en otro hilo y cada 5 s (antes daba un tirón); el meteorito pasa por detrás (borroso a través de la letra); Relacionadas usa core.related (ya es solo YouTube Music); opción Automática en Fuentes. Marca: UI-C14.
C14 (sobre T1o, contrato v0.15): Fuentes y Sinc −/+ ahora van en una fila DEBAJO del cuadro de la letra (se llega con ▼); la letra ya no usa ◀ ▶; el brillo solo en la palabra que se canta; el medidor de memoria va en otro hilo y cada 5 s (antes daba un tirón); el meteorito pasa por detrás (borroso a través de la letra); Relacionadas usa core.related (ya es solo YouTube Music); opción Automática en Fuentes. Marca: UI-C14.
C15: Mis listas (biblioteca de la tele): crear, renombrar, borrar, agregar canciones desde cualquier menú ('Agregar a una lista') o el botón '+ Lista' del reproductor, reproducir todo o aleatorio, exportar a M3U y CSV (carpeta de la app) e importar M3U/CSV (selector de archivos o carpeta de la app; a las canciones sin link se les busca la de YouTube Music). Inicio con 4 tarjetas. Marca: UI-C15.
C16 (sobre T1r, contrato v0.18): traducción de la letra al español (Gemini) debajo de cada línea, con botón 'Traducir' (llave, reintentar, apagar, modelo); los fallos PLAYBACK_FAILED y YT_FAILED muestran el mensaje completo en una ventana; Mis listas (C15) con importar/exportar M3U y CSV. Marca: UI-C16.
C17 (sobre T1s, contrato v0.19): listas entre el celular y la tele: 'Enviar al celular' en el menú de una lista y recibir las que manda el celular (si ya existe una con ese nombre se le agregan las nuevas). Relacionadas y siguiente automático ya usan la mezcla de YouTube desde el núcleo. Marca: UI-C17.
C18: la hora de la tele arriba a la derecha en el menú de inicio (usa el formato 12/24 h de la tele). Marca: UI-C18.
C19: la traducción ya no es automática: solo traduce la canción para la que pulsas 'Traducir' y se apaga al cambiar de canción; el coro que se canta y la traducción de lo que se canta salen un poco más grandes (las líneas de al lado no cambian). Marca: UI-C19.
C20: logo nuevo de MusicTV (ícono 192x192 y banner de Android TV 320x180 hechos con la imagen de Maycol). Solo se reemplazaron app/src/main/res/mipmap-xxxhdpi/ic_launcher.png y app/src/main/res/drawable-xhdpi/banner.png; el AndroidManifest no cambió.
