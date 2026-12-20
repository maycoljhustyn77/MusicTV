# CONTRACT-TV.md — MusicTV (Android TV)

**Versión 0.19 · 2026-12-20.** Lo escribe y lo cambia SOLO Claude B (núcleo). Claude C (interfaz de la tele) y Claude A (pantallas del celular) lo leen y piden cambios a través de Maycol.
Cada cambio se anota al final en "Cambios".

**Estado de cada cosa (v0.15):**
- **NUEVO en T1o (a pedido de Claude C; API sin firmas nuevas, solo valores nuevos — ver "Cambios" v0.15):** (1) `related(track)` y el autoplay devuelven **solo canciones de YouTube Music** (`isSong = true`); (2) los coros (`bgWords`) y las palabras del celular conservan su espacio al final; (3) `lyricsOptions` trae una opción especial `id="auto"` y `chooseLyrics(id, "auto")` vuelve a la letra automática; (4) las portadas de Guardadas se guardan en disco y `cover()` las lee de ahí (funcionan sin internet).
- **NUEVO en T1n — elegir la letra a mano (cambio de API, ver 5.1):** `data class LyricsOption(id, source, provider?, level)`, `suspend fun lyricsOptions(track): List<LyricsOption>` y `fun chooseLyrics(trackId, optionId)`. **Claude C: ahí va el botón "Elegir letra".**
- **REAL desde T1g (paso 1):** reproducción (YouTube solo audio, ExoPlayer + NewPipeExtractor), cola, autoplay, `search`, `related`, `releaseUi/resumeUi`, volumen.
- **REAL desde T1h (paso 2):** `lyrics` (8 fuentes de internet + la letra que manda el celular guardada en disco; ver sección 5). `storage.usedBytes` ya cuenta las letras guardadas.
- **REAL desde T1i (paso 3):** Guardadas: `save`, `cancelSave`, `deleteSaved`, `playSaved`, `saved`, `downloads`, `storage`, `setStorageLimitMb` (se recuerda). Ver sección 2.2. **Cambio de API (chica): `LyricsLine` ahora trae `agent` y `bg`** (ver sección 5; C: hay que leerlos si quieren colores/lados por cantante o letra de fondo más chica).
- **NUEVO en T1j — búsqueda estilo Metrolist + portadas (cambio de API, ver 2.3):** `search` devuelve primero las **canciones de YouTube Music** (`Track.isSong = true`, con portada cuadrada) y después los videos normales; y existe `suspend fun cover(url, sizePx): Bitmap?` con una caché única de portadas. **Claude C: hay que dibujar la portada** (hoy la UI no usa imágenes) y, si quiere, separar "Canciones" / "Videos" con `isSong`.
- **REAL desde T1k (paso 4):** emparejar y controlar desde el celular (servidor TCP, NSD, código/QR, token, bloqueo, cola, letras del celular). Ver sección 4 y las "Precisiones de la implementación" 4.6. La API de `api/` NO cambió (solo `Err.TOO_MANY_CLIENTS`).
- **REAL desde T1l (paso 5):** partes separadas. La tele NO separa nada: recibe `voice` y `music` ya hechos por el celular y los toca. `setStem(BOTH|VOICE|MUSIC)`, `state.stem`, `state.stemsAvailable`, `SavedTrack.hasStems`, `CoreEvent.StemsReceived`. Ver 4.4 y 4.7. API de `api/` sin cambios.
- **Ya no queda nada en `NOT_READY`** (el código sigue existiendo por compatibilidad).
- Nada está compilado con Android ni probado en una TV todavía: lo confirma el primer build de GitHub y la prueba de Maycol. (El núcleo SÍ se compiló y probó en un PC con piezas falsas de Android; ver cambios v0.7/v0.8.) `CoreProvider.USE_FAKE_CORE = true` devuelve otra vez el núcleo falso (solo para ver la pantalla).

## Datos reales de la tele de Maycol (foto de "Info del sistema")
**Android 14** (no 11), **1 GB de RAM**, **4 núcleos**, **GPU Mali-450** (muy débil: poco relleno), **8 GB de almacenamiento en total**, modelo genérico "SMART_TV", firmware 2025-08-21. Todo lo que dice "Android 11" en versiones anteriores se lee como Android 14. Consecuencias:
- `targetSdk 34`; `PlaybackService` con `foregroundServiceType="mediaPlayback"`; permisos `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK` y `POST_NOTIFICATIONS` (API 33+). La interfaz pide `POST_NOTIFICATIONS` una sola vez, al primer `play`; si lo niegan, la música suena igual. El servicio de reproducción solo se inicia con la app visible (Android 14 restringe iniciarlo desde segundo plano).
- 4 núcleos: nada de varios hilos pesados a la vez; el núcleo usa lo mínimo.
- Mali-450 (OpenGL ES 2.0): ver sección 6.

---

## 0. Decisiones (a pedido de la revisión de Claude A)

| Tema | Decisión |
|---|---|
| Coroutines | **Sí, kotlinx-coroutines (la parte básica)**, porque `StateFlow` las necesita. Uso permitido: `StateFlow`, `SharedFlow`, `suspend`, `launch`. Nada de canales complicados ni mil corrutinas. |
| Canal tele ↔ celular | **Mensajes JSON, uno por línea, sobre un socket TCP directo** (no WebSocket, no HTTP). Menos código y menos errores; los dos extremos son nativos. Los sockets directos no caen en la política de Android que bloquea HTTP sin cifrar (esa política solo mira a las librerías HTTP) → **no hace falta `networkSecurityConfig`**. Lo verifico antes de programar el servidor. |
| Archivos de partes separadas | **Por el mismo canal, en trozos** (sección 4.4). Sin subida HTTP. |
| Servicio | Solo mientras suena música (servicio de reproducción con notificación). El servidor de emparejado funciona mientras la app está abierta o sonando; **si la app está cerrada, el celular no puede despertarla**. |
| UI | Decide C (vistas/Leanback o Compose for TV). Presupuesto de memoria en la sección 6. |

## 1. Lo que hace cada carpeta

- `core/` (B): reproducir, letras, guardadas, emparejado, API. Paquete `com.musictv.core`.
- `ui/` (C): pantallas. Solo usa `com.musictv.core.api.*`. **Nunca** importa nada de `core/` fuera de `api`.
- El celular (A) usa el protocolo de la sección 4 (a través del plugin nativo T2).

Para trabajar sin esperar: `FakeMusicTvCore` (en `core/.../fake/`) cumple la misma interfaz con datos de ejemplo.

## 2. API del núcleo para la interfaz — `MusicTvCore` (Kotlin, ver `core/src/main/kotlin/com/musictv/core/api/`)

Estados (`StateFlow`, siempre tienen valor): `state: PlayerState`, `lyrics: LyricsState`, `pairing: PairingState`, `saved: List<SavedTrack>`, `storage: StorageInfo`, `downloads: Map<id, percent>`.
Avisos sueltos: `events: SharedFlow<CoreEvent>`. Bandera: `lowRam: Boolean`.

Cola: `queue: StateFlow<QueueState>` (`items` + `index`); `play(Track)` (la cola pasa a ser solo esa), `playList(tracks, startIndex)`, `enqueue(Track)`, `playNext(Track)`, `removeFromQueue(index)`, `moveInQueue(from,to)`, `playQueueIndex(index)`, `clearQueue()`, `setAutoplay(Boolean)` (`PlayerState.autoplay`). Máximo 100; si se pasa, `QUEUE_FULL`. `unlockPairing()` quita el bloqueo LOCKED.

Comandos (nunca lanzan; los fallos salen por `events`/`state.error`):
`play(Track)`, `pause()`, `resume()`, `seek(sec)`, `next()`, `prev()`, `setVolume(0..100)`, `setStem(BOTH|VOICE|MUSIC)`, `playSaved(id)`, `save(Track)`, `cancelSave(id)`, `deleteSaved(id)`, `setStorageLimitMb(128|256|512|1024)`, `startPairing()`, `stopPairing()`, `revokeDevice(id)`, `revokeAll()`, `suspend search(query)` y `suspend related(track)` (**búsqueda real en YouTube desde la tele**; lanzan `CoreException(code)` con `YT_FAILED` o `NO_NETWORK`), `releaseUi()`, `resumeUi()`, `shutdown()`.

**Posición de reproducción:** `state` no se actualiza en cada cuadro. Trae `positionSec` en el instante `updatedAtMs`; si `playing`, la posición actual es `positionSec + (System.currentTimeMillis() - updatedAtMs)/1000`. La interfaz la calcula ella (así la letra palabra por palabra va fluida sin gastar CPU en el núcleo). El núcleo refresca `state` ~cada 500 ms mientras suena.

**Pantalla encendida:** mientras `state.playing`, la interfaz (C) debe mantener la pantalla encendida (`keepScreenOn`/`FLAG_KEEP_SCREEN_ON`) y quitarlo al pausar.

**Ciclo de vida:** `onStop` de la pantalla → `releaseUi()`; `onStart` → `resumeUi()`. Si no suena nada, el núcleo suelta el reproductor y los buffers. Al cambiar de canción se sueltan los de la anterior.

**Letra** (`LyricsState`): `level` = `word` | `line` | `plain` | `none` | `loading`. `lines[].t` en segundos; `words[]` solo con `word`. `source` = quien respondió; `"phone"` si la mandó el celular (esa gana siempre sobre las de internet). `provider` = proveedor real cuando `source` es un agregador (ver sección 5).

### 2.1 Cómo se comporta la reproducción real (paso 1)

- **`state.playing`** es lo que el usuario *quiere* (true mientras carga y mientras suena); si está cargando o con la red lenta, `state.buffering` es true. Así el botón no parpadea entre play y pausa. Pasa a false al pausar, al terminar la cola o tras un error sin salida.
- **Cola:** `play(t)` = cola de una sola canción. `playList(l, i)`: si hay más de 100 se recorta (primeras 100, o 100 desde `i` si `i ≥ 100`) y sale `QUEUE_FULL`. `enqueue`/`playNext` con la cola vacía equivalen a `play`. Con la cola llena (100): `QUEUE_FULL`. `removeFromQueue` de la que suena pasa a la siguiente; si era la última (y no hay autoplay) no queda ninguna actual (`state.track = null`, `queueIndex = -1`). `prev()`: si van más de 3 s o es la primera, vuelve al inicio; si no, la anterior. `next()` en la última: con `autoplay` busca relacionados; sin `autoplay` no hace nada.
- **Autoplay:** al terminar la última canción, el núcleo pide `related` de YouTube, agrega las que no estén ya en la cola (si se llena, descarta las más viejas ya escuchadas) y sigue. Si no hay nada nuevo, se detiene.
- **Errores de una canción:** si un formato falla prueba el siguiente (hasta 4); si todos fallan vuelve a pedir la lista a YouTube una vez (las URLs caducan) y sigue desde donde iba; si aún falla: evento `PLAYBACK_FAILED`/`YT_FAILED` y salta a la siguiente de la cola (máximo 3 saltos seguidos; después se detiene con `state.error`). Sin red (`NO_NETWORK`) o con YouTube pidiendo verificación no se salta nada: se detiene y avisa.
- **Memoria:** buffers de 15–30 s (tope 3 MB), sin video, sin carátula. Con la pantalla oculta (`releaseUi`) y en pausa, a los 60 s se suelta el reproductor y se cierra el servicio; `resume()` o `resumeUi()`+`resume()` lo vuelven a crear y siguen desde la posición guardada (hay una pausa corta mientras se relee YouTube). Mientras suena con la pantalla oculta, la música sigue (servicio en primer plano).
- **Hilos:** los comandos se pueden llamar desde cualquier hilo (el núcleo los pasa al principal). `search`/`related` son `suspend`.

### 2.3 Búsqueda y portadas (T1j)

- **`search(query)`** hace dos búsquedas a la vez en YouTube: el filtro **"Canciones" de YouTube Music** (hasta 12; `isSong = true`; portada cuadrada y artista limpio) y los **videos** normales (hasta 15; `isSong = false`). La lista sale **canciones primero, luego videos**, sin repetir ids (si un video es la misma canción, queda la de música). Si una de las dos falla se muestra la otra; si fallan las dos (o una falla y la otra no trae nada) lanza `CoreException` (`NO_NETWORK`/`YT_FAILED`). Todas se reproducen igual (mismo id de video).
- **`Track.thumbnailUrl`** ya viene con la dirección de la portada (las de música se piden en 360×360). **`cover(url, sizePx)`** (suspend) devuelve el `Bitmap` ya reducido (RGB_565) o `null` (nunca lanza). **UNA** caché para toda la app: tope 6 MB (4 MB si `lowRam`), 2 bajadas a la vez, sin repetir la misma, máx. 400 KB por imagen, solo https de `ytimg.com`/`googleusercontent.com`/`ggpht.com`, un fallo no se reintenta por 60 s. `releaseUi()` la vacía. **La UI no debe guardar bitmaps por su cuenta ni usar Glide/Coil**; pedir `sizePx` ≈ el tamaño real en pantalla (100–200 para filas de lista).
- **Portadas de Guardadas sin internet (desde T1o):** al guardar una canción se baja también su miniatura (tal cual viene, máx. 200 KB; si falla, la canción se guarda igual) y queda como `<id>.cover` junto al audio; **cuenta dentro del límite de Guardadas** (`SavedTrack.bytes`, `storage.usedBytes`) y se borra con la canción. `cover(url, sizePx)` mira **primero el disco** (una canción guardada con esa `thumbnailUrl`) y solo si no hay baja de internet (con o sin internet, la firma es la misma). Las guardadas de **antes de T1o** no tienen miniatura en disco: se guarda sola la primera vez que se pide su portada **con internet** (después ya funciona offline). Pedir la portada con la **misma `thumbnailUrl` que trae `SavedTrack.track`** (la UI ya lo hace).
- **`related(track)` (desde T1o):** devuelve **solo canciones de YouTube Music** (`isSong = true`, portada cuadrada), sin la que suena ni otras versiones con el mismo título, sin repetidos, de 45 s a 15 min, máx. 20. Se buscan con el filtro "Canciones" por el artista (o por el "Artista" de un título "Artista - Canción"). **Solo** si eso no da nada (sin internet de música, artista raro) cae a lo de antes (videos relacionados de YouTube, `isSong = false`): la UI no debe asumir `isSong = true`. **El autoplay usa lo mismo** (las canciones que agrega también salen con `isSong = true`). **Cambió en T1s (v0.19), mismas firmas:** ahora el orden es (1) si lo que suena es un VIDEO (`track.isSong == false`), se busca su **canción equivalente en YouTube Music** (por título y artista; debe coincidir el título) y se parte de ella; (2) se toma la **mezcla `RD<id>` de YouTube** de esa canción (mismo estilo, no solo el mismo artista: con Cuco salen otros del mismo estilo) y se queda solo con lo que parece canción (canales "- Topic" siempre; los demás si duran de 1 a 10 min y el título no parece reacción/podcast/álbum entero/"N horas"); (3) si la mezcla trae menos de 6, se completa con canciones del artista (lo de T1o); (4) si no hay mezcla, lo de T1o y al final videos relacionados. `isSong = true` solo en lo que salió de canal Topic o del filtro Canciones: **las de la mezcla que no son Topic llegan con `isSong=false`** (pueden traer portada 16:9). El autoplay usa lo mismo, con el `isSong` de la canción que suena. **No pude comprobar la mezcla contra YouTube real** (ver "Cambios" v0.19).
- Las de **video normal** son 16:9: la UI las recorta al cuadrado (`centerCrop`).

### 2.2 Cómo se comporta Guardadas (REAL desde T1i, paso 3)

- **`save(track)`**: baja el audio de YouTube a la tele (en trozos de 1 MB, 3 conexiones a la vez, **una canción por vez**; las demás quedan en fila). Mientras tanto `downloads[id]` va de 0 a 100 (la UI muestra "bajando N (pct%)"). Al terminar: evento `Downloaded(id)`, la canción aparece en `saved` y se guarda también su letra si hay (la del celular, la de internet ya leída o, si no, se busca). Si ya está guardada o ya se está bajando, no hace nada. Errores por `events`: `BAD_ID`, `STORAGE_FULL` (se pasó el límite o quedarían menos de 600 MB libres), `NO_NETWORK`, `DOWNLOAD_FAILED`. Si falla o se cancela **no queda nada a medias**.
- **`cancelSave(id)`**: corta la descarga (o la saca de la fila) y borra lo que se había bajado; no avisa nada. **`deleteSaved(id)`**: cancela si se estaba bajando y borra audio, letra y partes de esa canción. No toca la letra que mandó el celular.
- **`saved: List<SavedTrack>`**: la más nueva primero. `track.source == "offline"` (los demás campos salen de lo guardado; `thumbnailUrl` queda como la guardó YouTube pero la UI no debe bajarla). `bytes` = audio + letra + partes. `hasLyrics` / `hasStems` informan qué trae.
- **`playSaved(id)`**: cola = solo esa y suena **desde el archivo, sin internet y sin pedir nada a YouTube**. Si el archivo ya no existe: `NOT_FOUND`. Si no se puede leer: `PLAYBACK_FAILED` y salta a la siguiente.
- **Cualquier `play`/`enqueue`/`playList` de una canción que ya está guardada también suena del archivo** (aunque la UI la haya pedido como `youtube`): ahorra datos y es más rápido. Si el archivo está dañado, sigue por internet desde donde iba.
- **Letra de una guardada**: orden = celular → la guardada con la canción → memoria → internet. Si la tele no tiene internet, la guardada igual muestra su letra.
- **`storage`**: `usedBytes` = todo Guardadas + letras del celular; `limitBytes` = el elegido, o en automático el 20 % del espacio (libre + ya usado) con tope de 512 MB; `deviceFreeBytes` = libre del equipo. Se actualiza al terminar/borrar/cambiar límite (no durante la descarga: para eso están los `downloads`). `setStorageLimitMb(128|256|512|1024)` se guarda y se recuerda al reabrir; otros valores se ignoran. Cambiar el límite NO borra nada: si queda por debajo de lo usado solo impide guardar más.
- **Descargas y pantalla oculta:** siguen mientras la app esté viva (no hay servicio de descargas todavía). `shutdown()` las corta y limpia.
- **Hilos:** la lectura/borrado de disco es en otro hilo; la UI solo ve los StateFlow.

## 3. Códigos de error (texto fijo)

| Código | Cuándo |
|---|---|
| `BAD_CODE` | El código de emparejar no coincide |
| `CODE_EXPIRED` | El código caducó (dura 120 s) |
| `LOCKED` | 5 intentos fallidos: bloqueado un rato (viene `retryAfterSec`) |
| `NOT_PAIRING` | La tele no está en la pantalla "Emparejar" |
| `UNAUTHORIZED` | Mensaje antes de identificarse |
| `BAD_TOKEN` | Token desconocido o revocado: hay que emparejar de nuevo |
| `TOO_MANY_DEVICES` | Ya hay 5 celulares emparejados |
| `NOT_LOCAL` | La conexión no viene de una red privada |
| `TOO_MANY_CLIENTS` | Ya hay 2 celulares conectados a la vez (nuevo en v0.11) |
| `UNSUPPORTED_VERSION` | Versión del protocolo no soportada |
| `NO_NETWORK` | La tele no tiene red local |
| `PORT_BUSY` | No se pudo abrir ningún puerto |
| `BAD_MESSAGE` | JSON roto o campos que faltan |
| `TOO_BIG` | Línea de más de 64 KB (512 KB si es `lyrics`) |
| `BAD_ID` | Un `id` que no es un ID de YouTube (11 caracteres A-Z a-z 0-9 _ -) |
| `QUEUE_FULL` | La cola ya tiene 100 canciones |
| `BUSY` | Hay otra subida de stem en curso |
| `NOT_FOUND` | Canción o id que no existe |
| `YT_FAILED` | No se pudo resolver el video |
| `PLAYBACK_FAILED` | El reproductor falló |
| `LYRICS_BAD` | La letra enviada no se pudo leer |
| `NOT_READY` | Esa función no está disponible en esta versión (ya no lo usa ningún comando; se conserva por compatibilidad) |
| `STORAGE_FULL` | Guardadas llegó al límite o queda muy poco disco |
| `DOWNLOAD_FAILED` | Falló la descarga |
| `TRANSLATE_FAILED` | (v0.18) No se pudo traducir la letra; el `message` dice por qué (sin internet, Gemini devolvió algo raro, letra bloqueada...) |
| `TRANSLATE_KEY_BAD` | (v0.18) La llave de Gemini no sirve |
| `TRANSLATE_LIMIT` | (v0.18) Se acabó el cupo gratis de Gemini (se renueva cada día) |
| `STEM_BAD` | El archivo recibido no coincide en tamaño o hash |
| `STEM_TOO_BIG` | Un archivo de stem pasa de 25 MB |

## 4. Protocolo tele ↔ celular, versión `v: 1`

### 4.1 Transporte
- TCP directo. **Un mensaje = un objeto JSON en UNA línea, terminada en `\n`**, UTF-8. Máximo **64 KB por línea**, salvo el mensaje `lyrics`, que puede llegar a **512 KB** (un rap largo con palabra por palabra pasa de 64 KB). Si se pasa, `TOO_BIG` y se cierra. Por eso el lector de líneas admite hasta 512 KB, pero rechaza con `TOO_BIG` cualquier otro tipo de mensaje de más de 64 KB.
- Todos los mensajes llevan `"t"` (tipo). Opcional `"n"` (número que el emisor elige; la respuesta lo repite).
- Puerto: 48750; si está ocupado, uno libre (va en el QR y en NSD).
- Descubrimiento: NSD `_musictv._tcp`, nombre `MusicTV-xxxx`, texto `v=1`. Si NSD falla, el celular escribe la IP a mano (la pantalla "Emparejar" de la tele muestra IP y puerto).
- Solo acepta conexiones cuyo origen sea de red privada (10.x, 172.16–31.x, 192.168.x, 169.254.x). Si no, `NOT_LOCAL`.

### 4.1b Validación de `id` (seguridad)
**Todo `id` que llega del celular se valida antes de usarlo**: debe cumplir exactamente `^[A-Za-z0-9_-]{11}$` (ID de YouTube). Si no, error `BAD_ID` y no se hace nada. Ningún `id` se usa jamás para armar una ruta de archivo sin pasar por esa validación; los archivos se nombran con el id ya validado más una extensión fija. Lo mismo vale para `source` (solo `youtube` u `offline`), `part` (solo `voice` o `music`), `mode`, `format`, y para los números (`sec`, `v`, `index`, `seq`, `bytes`: rango y tipo comprobados).

### 4.2 Emparejar y reconectar
**QR:** `musictv://IP:PUERTO?code=123456`. Código de 6 números, dura 120 s y se renueva solo mientras la pantalla "Emparejar" está abierta. Fuera de esa pantalla no se aceptan códigos (`NOT_PAIRING`).

Primera vez (celular → tele): `{"t":"pair","v":1,"code":"123456","name":"Mi celular","deviceId":"<id estable del celular>"}`
Respuesta: `{"t":"welcome","v":1,"tvName":"MusicTV-ab12","token":"<64 hex>"}` — **el token solo se manda esta vez.** La tele guarda solo su hash (SHA-256), el nombre y la última vez visto.

Reconectar (sin código): `{"t":"hello","v":1,"token":"<64 hex>","name":"Mi celular"}` → `{"t":"welcome","v":1,"tvName":"MusicTV-ab12"}` o `{"t":"error","code":"BAD_TOKEN"}`.

- **El token se recuerda:** el celular lo guarda y reconecta solo, sin pedir código. El código solo hace falta para el primer emparejado.
- **Revocar:** en la tele (`revokeDevice(id)` / `revokeAll()`, botón en la pantalla "Emparejar"), o desde el celular con `{"t":"unpair"}`. Después de revocar, `hello` da `BAD_TOKEN`.
- Máximo 5 celulares; el sexto da `TOO_MANY_DEVICES` (hay que revocar uno).
- **Bloqueo GLOBAL:** hay un solo contador de códigos malos para toda la tele (no por conexión ni por IP). 5 códigos malos seguidos, vengan de quien vengan → `LOCKED` 60 s para TODOS (se duplica en cada nuevo bloqueo, tope 10 min). Mientras dura, ni siquiera un código correcto se acepta. El contador se pone en cero con un emparejado correcto. Quien tenga la tele en la mano puede quitar el bloqueo con el botón de la pantalla Emparejar (`unlockPairing()`). (Costo conocido: alguien en tu Wi-Fi puede bloquearte el emparejado; no puede entrar.) Aplica solo a `pair`; `hello` con token no cuenta.
- Antes de `welcome`, cualquier otro mensaje da `UNAUTHORIZED`. Si no llega `pair`/`hello` en 10 s, se cierra.
- Latido: el celular manda `{"t":"ping"}` cada 15 s → la tele responde `{"t":"pong"}`. 60 s sin nada, se cierra.
- Se aceptan hasta 2 celulares conectados a la vez.

### 4.3 Comandos del celular
| Mensaje | Efecto |
|---|---|
| `{"t":"play","source":"youtube","id":"<videoId>","title":"…","artist":"…"}` | Reproduce (title/artist son pistas opcionales hasta que la tele resuelva el video). `source:"offline"` = una guardada. |
| `{"t":"pause"}` / `{"t":"resume"}` | |
| `{"t":"seek","sec":83.5}` | |
| `{"t":"next"}` / `{"t":"prev"}` | |
| `{"t":"volume","v":0-100}` | |
| `{"t":"stem","mode":"both"\|"voice"\|"music"}` | Solo si hay partes para esa canción; si no, `NOT_FOUND`. |
| `{"t":"lyrics","id":"<videoId>","format":"json"\|"lrc","text":"…"}` | Guarda la letra de esa canción (gana sobre las de internet). `lrc` = texto LRC normal. `json` = la misma estructura que devuelve `lyrics()` del plugin del celular: `{level, lines:[{t,text,words:[{t,d,text}]}], plain}`. Respuesta: `{"t":"lyricsOk","id":"…","level":"word"}` o error `LYRICS_BAD`. (Si el "JSON v2" de la página es distinto, A lo convierte a esta forma.) |
| `{"t":"enqueue","source":"youtube","id":"…","title":"…","artist":"…"}` | Agrega al final de la cola (máx. 100; si no, `QUEUE_FULL`). |
| `{"t":"playNext","source":"youtube","id":"…"}` | La pone justo después de la que suena. |
| `{"t":"dequeue","index":3}` | Quita ese elemento de la cola. |
| `{"t":"move","from":3,"to":1}` | Cambia de lugar. |
| `{"t":"playIndex","index":2}` | Salta a ese elemento de la cola. |
| `{"t":"clearQueue"}` | Deja solo la que suena. |
| `{"t":"autoplay","on":true}` | Activa o apaga el autoplay (al acabar la cola, sigue con relacionadas). |
| `{"t":"unpair"}` | Olvida a este celular. |
| `{"t":"stemAbort"}` | (v0.16) El celular canceló la subida de una parte: la tele tira lo recibido y queda libre al instante (sin esto, otra subida daría `BUSY` hasta 30 s). Responde `{"t":"stemAborted"}`. Sin subida en curso no hace nada (responde igual). Una tele más vieja responde `BAD_MESSAGE` "tipo de mensaje desconocido": es inofensivo. |
| `{"t":"volume","v":0-100}` | OJO: aquí `v` es el VOLUMEN, no la versión del protocolo. |

### 4.4 Partes separadas (stems), por el mismo canal
Cada canción tiene hasta 2 archivos: `voice` y `music` (.m4a, 3–5 MB cada uno; tope 25 MB).
1. `{"t":"stemBegin","id":"<videoId>","part":"voice"|"music","bytes":4200000,"sha256":"<hex>"}` → la tele responde `{"t":"stemReady","id":"…","part":"…"}` o error (`BUSY`, `STEM_TOO_BIG`, `STORAGE_FULL`).
2. `{"t":"stemChunk","id":"…","part":"…","seq":0,"data":"<base64 de hasta 32 KB>"}` (queda bajo los 64 KB por línea). La tele confirma cada trozo con `{"t":"stemAck","id":"…","part":"…","seq":0}`. **Máximo 8 trozos sin confirmar** a la vez.
3. `{"t":"stemEnd","id":"…","part":"…"}` → la tele revisa tamaño y SHA-256 y responde `{"t":"stemOk",…}` o `STEM_BAD`.
Una subida a la vez. Se guarda al lado de la canción; cuenta dentro del límite de Guardadas.

### 4.5 Mensajes de la tele
`{"t":"state","playing":true,"positionSec":83.5,"durationSec":200,"title":"…","artist":"…","id":"…","volume":80,"stem":"both","stemsAvailable":false,"buffering":false}` — cada ~500 ms **mientras haya un celular conectado y suene algo**; y una vez en cada cambio (pausa, canción nueva, volumen…).
También `{"t":"queue","index":1,"items":[{"id":"…","title":"…","artist":"…","durationSec":200}]}` cada vez que cambia la cola (máx. 100 elementos). Y: `welcome`, `pong`, `lyricsOk`, `stemReady`, `stemAck`, `stemOk`, `error`:
`{"t":"error","code":"BAD_CODE","message":"…","n":3,"retryAfterSec":60}` (`n` y `retryAfterSec` solo si aplican).

### 4.5b Listas (v0.19) — celular ↔ tele
Una lista = nombre + canciones. **La tele no guarda listas del celular**: solo las recibe y las manda (las listas viven en la UI de la tele y en la página del celular).
| Sentido | Mensaje | Reglas |
|---|---|---|
| celular → tele | `{"t":"playlist","name":"Mi lista","tracks":[{"id":"<11 caracteres>","title":"…","artist":"…","durationSec":123}]}` | `name` 1–100 caracteres (se recortan espacios y caracteres de control); `tracks` de 1 a **300**; cada `id` es un id de YouTube de 11 caracteres (si no, `BAD_ID` y no se acepta NINGUNA); `title`/`artist` opcionales (se recortan a 200); `durationSec` opcional 0–86400 (si falta, 0). Línea de hasta 512 KB (como `lyrics`). Responde `{"t":"playlistOk","name":"…","count":N}` (con el `n` del celular). Errores: `BAD_MESSAGE`, `BAD_ID`. La tele emite `CoreEvent.PlaylistReceived(name, tracks)` (las pistas son `Track(source="youtube", …)`). |
| tele → celular | `{"t":"playlist","v":1,"name":"…","tracks":[{"id","title","artist","durationSec"?}]}` | La manda `MusicTvCore.sendPlaylist(name, tracks): Int` a **todos** los celulares conectados; devuelve a cuántos (0 = ninguno conectado; la tele no la guarda para después). Mismos límites; si no cumple no manda nada, emite `CoreEvent.Error(BAD_MESSAGE)` y devuelve 0. |
El núcleo **no hace nada con la lista** al recibirla (no toca la cola): la UI decide (guardarla, mostrar un aviso, reproducirla con `play/enqueue`).

### 4.6 Precisiones de la implementación (REAL desde T1k) — Claude A: esto es lo que el celular debe esperar
- **El servidor está abierto mientras la app de la tele esté viva** (no solo en la pantalla Emparejar), así los celulares ya emparejados reconectan solos con `hello`. Si la tele no está en la pantalla Emparejar, `pair` da `NOT_PAIRING`. NSD (`_musictv._tcp`) se anuncia al abrir el servidor; no se pudo probar en una red real.
- **`n`**: si el celular manda `n` (número entero o texto corto), **toda** respuesta a ese mensaje lo repite (`error`, `welcome`, `pong`, `lyricsOk`). Los mensajes que la tele manda por su cuenta (`state`, `queue`, errores del reproductor) no llevan `n`.
- **`deviceId`** del celular: `^[A-Za-z0-9_.:-]{1,64}$` (si falta o no cumple, la tele le inventa uno). Emparejar con un `deviceId` que ya existe lo REEMPLAZA (token nuevo). `name`: sin caracteres de control, máx. 40.
- **Tras `welcome` la tele manda de una vez** el último `state` y `queue` que tenga; después `state` en cada cambio y cada ~500 ms mientras suene (aunque la pantalla de la tele esté apagada), y `queue` en cada cambio. `state` trae además de lo del 4.5: `autoplay` (bool), `queueIndex` (int) y, si hay, `error` (código). `stem` va en minúsculas (`both|voice|music`).
- **Errores de la tele llegan al celular**: cualquier error del núcleo (`QUEUE_FULL`, `NOT_FOUND`, `NO_NETWORK`, `PLAYBACK_FAILED`, `STORAGE_FULL`…) se manda a todos los celulares conectados como `{"t":"error","code":…,"message":…}` sin `n`.
- **Códigos**: se aceptan 5 malos seguidos (de cualquier conexión) y al 5.º la respuesta ya es `LOCKED` con `retryAfterSec` (60 s, luego 120, 240… tope 600). Un código que acaba de caducar da `CODE_EXPIRED` y NO cuenta como malo. El código es **de un solo uso** y se renueva al emparejar. `TOO_MANY_DEVICES` y `TOO_MANY_CLIENTS` no gastan ni el código ni el contador.
- **Límites**: antes de identificarse, líneas de hasta 4 KB (si no, `TOO_BIG`); después 64 KB, y 512 KB solo `lyrics`. Más de 500 mensajes por segundo corta la conexión (era 80 hasta T1k; sube por los trozos de las partes). Hasta 6 conexiones abiertas en total y 2 identificadas. Sin identificarse en 10 s se cierra; ya identificado, 60 s sin recibir nada cierra (por eso el `ping` cada 15 s).
- **Comandos**: `source` solo `youtube`/`offline` (si falta, `youtube`); `title`/`artist` opcionales (máx. 200); `seek.sec` 0…1 000 000; `volume.v` entero 0…100; `index/from/to` enteros 0…1000; `autoplay.on` booleano de verdad. Lo que no cumple da `BAD_MESSAGE` (o `BAD_ID`) y no se ejecuta. Si el celular manda solo el `id` (sin título), la tele completa título/artista/duración cuando YouTube responde y lo refleja en `queue`.
- **`lyrics`**: responde `lyricsOk{id,level}` o `LYRICS_BAD` (ver sección 5; acepta `agent`/`bg`).
- La conexión es TCP **sin cifrar** dentro de la red de la casa (el token viaja una sola vez, en el `welcome`). Cualquiera en tu Wi-Fi que espíe esa conversación podría verlo; es un costo conocido y aceptado del diseño.

### 4.7 Partes separadas (REAL desde T1l)
- **Subida (celular → tele):** exactamente como en 4.4. Detalles de la tele: `bytes` 1…26 214 400 (más = `STEM_TOO_BIG`), `sha256` 64 hex, `part` `voice` o `music`; **una sola subida a la vez en toda la tele** (`BUSY` si otro celular está subiendo; una subida que lleva 30 s sin moverse se descarta y deja pasar a otra). Trozos de **hasta 32 KB** (sin decodificar), `seq` empieza en 0 y **debe ir sin saltos** (si no, `BAD_MESSAGE` y se cancela todo lo recibido de esa parte); la tele confirma cada trozo con `stemAck` apenas lo escribe. Si llegan más bytes de los anunciados, o el tamaño final o el hash no coinciden: `STEM_BAD` (o `BAD_MESSAGE`) y **no queda nada**. Si el celular se corta a la mitad, se borra lo recibido. Sin espacio (límite de Guardadas o piso de 600 MB libres): `STORAGE_FULL` ya en `stemBegin`. Las partes se pueden mandar en cualquier orden y por separado (voz ahora, música después).
- **Dónde quedan:** junto a la canción (`<id>.voice` / `<id>.music`), cuentan dentro del límite de Guardadas y `SavedTrack.hasStems` = están las dos. Si la canción **no está guardada** (solo se oyó por internet), sus partes se conservan igual pero **solo las de las 6 canciones más recientes**; las demás se borran solas (y las de más de 7 días). `CoreEvent.StemsReceived(trackId)` sale cuando ya están **las dos** partes de esa canción.
- **`state.stemsAvailable`** = la canción que suena tiene **las dos** partes. **`state.stem`** = lo que suena ahora (`both`/`voice`/`music`).
- **`setStem(mode)`** (también desde el celular con `{"t":"stem","mode":"voice"}`): cambia al archivo de esa parte **en el mismo punto** de la canción y **respetando pausa/reproducción** (en pausa cambia sin empezar a sonar). Volver a `BOTH` vuelve a la canción completa (guardada: del archivo; si no, de internet, puede tardar un par de segundos). Si la canción no tiene esa parte: error `NOT_FOUND` y no cambia nada. Sin canción sonando solo se anota para la próxima.
- **La elección se mantiene entre canciones:** si dejas "solo música" y pasas a otra canción que tenga las partes, suena solo música; si no las tiene, suena completa (y `state.stem` dice `both`) y al llegar a una que sí las tenga vuelve a "solo música".
- Si la parte no se puede leer: error `PLAYBACK_FAILED`, la tele vuelve sola a la canción completa desde el mismo punto y la elección vuelve a `BOTH`.
- Las partes no tienen letra propia: la letra es la de la canción (no se reinicia al cambiar de parte). Las dos partes y la canción completa deben durar casi lo mismo; si el celular separó otra versión del audio, el karaoke puede quedar corrido unos décimas de segundo (la tele no corrige eso).

## 5. Letras en la tele (REAL desde T1h)

**Cómo la ve la interfaz:** al empezar cada canción `lyrics` pasa a `level="loading"` (con `trackId`). Después, **progresivo**: en cuanto llega una letra con tiempos se publica (`line`), y si más tarde llega una mejor (`word`) se REEMPLAZA (la UI solo observa el StateFlow; `trackId` te dice a qué canción pertenece). Si ninguna fuente tiene nada: `level="none"`. `plain` = solo texto sin tiempos (`lines` vacío, texto en `plain`). `source` = quién respondió (`"phone"` si la mandó el celular), `provider` = proveedor real cuando `source` es un agregador (LiriQo o LyricsPlus). **La UI debe mostrar `source` y `provider` cuando existan** (lo piden las condiciones de LiriQo; C ya lo hace).

**Cantantes y voces de fondo (`LyricsLine.agent` / `LyricsLine.bg`, nuevo en v0.9):**
- `LyricsLine(t, text, words, agent: String? = null, bg: Boolean = false)`. `agent` = quién canta esa línea: `"v1"`, `"v2"`, `"v1000"` (TTML) o `"M"`, `"F"`, `"D"` (hombre, mujer, dueto); `null` = no se sabe. Solo letras y números, máx. 16 caracteres (si trae otra cosa se descarta).
- `bg = true` = línea de **voces de fondo**: el núcleo la pone **justo después de la línea principal** y con el **mismo `agent`**, con su propio `t`/`words` (puede solaparse en el tiempo con la principal). La UI decide cómo mostrarla (más chica, más clara, etc.). Las líneas `bg` no entran en `plain`.
- Qué lee el núcleo de lo que manda el celular: **JSON** → por línea `agent`, `bgText`, `bgWords` (`[{t,d,text}]`) y, si ya viene como línea suelta, `bg:true`; **LRC** → prefijo de cantante al inicio de la línea (`v1:`, `v2:`, `M:`, `F:`, `D:`; "Manzana:" NO cuenta) y una línea `[bg: texto]` (con o sin palabras `<mm:ss.xx>`) justo debajo de la principal. También lo trae BetterLyrics (TTML `ttm:agent`) cuando existe. **Pendiente de confirmar con Claude A:** el formato exacto con que el celular exporta `agent`/`bg` en LRC (hoy acepto las convenciones de arriba).

**Espacios en las palabras (arreglado en T1o):** cada palabra de `words` y de `bgWords` trae su espacio al final (`"Want "`, `"my "`, `"life"`), salvo las sílabas que continúan la palabra (`"Ho"`, `"la "`). Si la letra viene sin espacios (p. ej. el JSON del celular, que ya manda `text` y `bgText` de la línea) el núcleo los reconstruye mirando ese texto; si no se puede alinear, se dejan como vinieron. Se corrigió además el TTML de BetterLyrics: los espacios entre palabras DENTRO del contenedor de coros se juntaban todos al final.

**Orden de prioridad** (siempre: palabra por palabra → línea → sin tiempos):
1. La que mandó el celular (disco): gana siempre y no se busca nada en internet.
2. La última de internet de esa canción (memoria, 6 canciones).
3. Fase A, a la vez: `BetterLyrics`, `QQ Music`, `Unison`, `LiriQo`, `LrcLib`. Si alguna da palabra por palabra gana la de más prioridad (en ese orden) con un margen de 0,8 s; la línea se muestra apenas llega.
4. Fase B (si no hubo palabra por palabra): `LyricsPlus`, y `KuGou` si ni siquiera hay línea.
5. Fase C (si no hay NADA): subtítulos de `YouTube` (sin tiempos).
Entre fuentes del mismo nivel: palabra = BetterLyrics > QQ > Unison > LiriQo > LyricsPlus; línea = LrcLib > Unison > BetterLyrics > QQ > LiriQo > KuGou > LyricsPlus; sin tiempos = LrcLib > Unison > BetterLyrics > QQ > LiriQo > LyricsPlus > YouTube. Tope de 8 s por fase; si cambias de canción la búsqueda se cancela.

**Fuentes** (mismos nombres que el plugin del celular):
- `BetterLyrics`, `QQ Music`, `KuGou` (vía `api.betterlyrics.org`), `Unison`, `LrcLib`, `YouTube` (subtítulos): igual que en el celular (hito 9).
- `LiriQo` (nueva): agregador `api.liriqo-alfarrizi.my.id/v1/lyrics?v=<id>&duration=<s>` (o `title`+`artist` si no hay id). **UNA** petición por canción, con `User-Agent` veraz (`MusicTV/<versión> (Android TV)`) y `X-Client-ID` estable (UUID generado una vez por instalación; obligatorios desde el 7-ene-2027). Respuesta: `primary` + `tracks[]` con `provider`, `syncLevel` (`syllable|word|line|plain`), `timed[]` (`start`/`end` en ms, `words[]`). Se elige el candidato de mejor nivel (a igualdad, el `primary`). Con 429 se respeta `Retry-After` (no se vuelve a preguntar a ese servidor hasta que pase); con 503 se espera 30 s. Condiciones: uso lícito, no saltarse límites, mostrar fuente/proveedor (README + Términos leídos).
- `LyricsPlus` (nueva): agregador `GET /v2/lyrics/get?title&artist&album&duration&source=apple,lyricsplus,musixmatch,spotify,musixmatch-word`; respuesta `type:"Word"` (cada línea con `syllabus`) o `"Line"`, tiempos en ms, `metadata.source` = proveedor. Hay 5 espejos; solo se prueba un segundo si el primero no responde o da 5xx (máx. 2). No dice nada de condiciones de uso → va de las últimas.
- Ambas son zona gris (reúnen letras de Apple, Musixmatch, Spotify sin permiso oficial), **no están probadas en vivo** (solo contra respuestas de ejemplo con el formato de su documentación) y pueden fallar o cerrar cuando quieran.
- **SimpMusic: fuera.** Sé que existe `GET /v1/{videoId}` (30 peticiones/min por IP), pero no pude verificar ni la dirección base ni los nombres de los campos de la respuesta. No lo invento: si Maycol consigue la dirección y un ejemplo de respuesta, se suma en un rato.

**Letra que manda el celular** (mensaje `lyrics`, ver 4.3): `format:"json"` = `{level?, lines:[{t,text,agent?,bg?,words:[{t,d,text}],bgText?,bgWords?}], plain}` (el nivel se calcula de lo que trae; `source` queda `"phone"`); `format:"lrc"` = LRC normal **o LRC "enhanced" con palabras** (`[mm:ss.xx]<mm:ss.xx>hola <mm:ss.xx>mundo` → palabra por palabra; sin marcas de tiempo → solo texto). Límites: ≤ 5000 líneas y ≤ 120 000 palabras, archivo ≤ 1 MB; si no se puede leer → `LYRICS_BAD`. Se guarda en disco (una por `id`, máx. 300), cuenta dentro del límite de Guardadas, y reemplaza al instante la letra de esa canción si está sonando (evento `LyricsReceived(id)`). El servidor de emparejado (paso 4) la entrega con `MusicTvCoreImpl.onPhoneLyrics(id, format, text)` → nivel o `null`.

### 5.1 Elegir la letra a mano (T1n)

- **`LyricsOption(id, source, provider, level)`**: `id` = identificador **opaco** (la UI solo lo devuelve a `chooseLyrics`; hoy es la fuente en minúsculas sin espacios, p. ej. `lrclib`, `qqmusic`, `liriqo`; si dos opciones chocaran lleva `_2`). `source` = nombre para mostrar (`"LrcLib"`, `"QQ Music"`…). `provider` = proveedor real cuando es un agregador (LiriQo/LyricsPlus), si no `null`. `level` = `"word"` | `"line"` | `"plain"`. **La UI debe mostrar `source` (y `provider` si existe).**
- **`suspend fun lyricsOptions(track)`**: consulta **las 8 fuentes a la vez** (sin importar si ya hay una letra) y devuelve **solo las que tienen letra**, ordenadas **palabra por palabra → línea → sin tiempos** (dentro de cada nivel, el orden normal de prioridad de arriba). Tarda como máximo ~8 s (casi siempre 1–3 s). Lista vacía = ninguna fuente tiene letra o no hay internet (no lanza). Id de canción inválido → `CoreException(BAD_ID)`. Si se cancela la corrutina, se corta la espera. **Es una consulta pesada: la UI debe pedirla solo cuando el usuario abre el selector, y mostrar "buscando…".**
- **Memoria:** las opciones quedan guardadas **solo de la ÚLTIMA canción consultada** (se reemplazan al pedir otra). Ocupan lo que ocupa una letra (unos KB).
- **`fun chooseLyrics(trackId, optionId)`**: carga esa opción en `lyrics` **como si la hubiera mandado el celular**: se guarda en disco (cuenta dentro del límite de Guardadas), gana sobre la automática (también la próxima vez que suene la canción) y, si esa canción está sonando, `lyrics` cambia al instante. Mantiene su `source`/`provider` originales (no pasa a `"phone"`). **No** emite `CoreEvent.LyricsReceived` (ese es solo del celular). Errores por `events`: `BAD_ID` (id mal formado), `NOT_FOUND` ("Esa letra ya no está en la lista. Vuelve a pedir las opciones.": la opción no existe o es de otra canción), `LYRICS_BAD`.
- **Opción "Automática" (desde T1o):** `lyricsOptions` pone **PRIMERA** una opción `LyricsOption(id="auto", source="Automática", provider=null, level="auto")`. **`level` vale `"auto"` solo en ella** (los demás: `word|line|plain`): la UI no debe mostrarle insignia de nivel, solo "Automática". Aparece **solo si hay algo que mostrar**: cuando hay otras opciones, o cuando la canción tiene una letra elegida a mano / mandada por el celular. Si no hay nada de nada la lista sigue **vacía** (como antes).
- **`chooseLyrics(trackId, "auto")`:** busca la letra de internet de siempre (usa la última que ya se leyó en memoria; si no, consulta las fuentes, hasta ~8 s) y **solo cuando la encuentra** borra la letra elegida a mano **o la que mandó el celular** para esa canción, reemplaza la copia guardada si la canción está en Guardadas y cambia `lyrics` al instante si está sonando. Mientras tanto `lyrics` NO cambia (no pasa por `loading`): la UI puede mostrar "buscando…" en el botón. Si no encuentra nada (sin internet, etc.) **no toca nada** y llega un error `NOT_FOUND` ("No encontré una letra automática para esta canción. Se queda la que tenías."). Funciona para la canción que suena o para la última de la que se pidieron opciones; para otra: `NOT_FOUND` ("Esa letra ya no está en la lista…"). `BAD_ID` si el id está mal.

## 6. Presupuesto de memoria para la interfaz (C)
Total de la app bajo ~280 MB; Java+nativo bajo ~160 MB. Estimado de lo mío: ~90–120 MB (todo estimado, nada medido). Pedido a C: interfaz bajo ~35 MB.
- **Pedido a C por la GPU Mali-450 (datos reales de la tele):**
  - El fondo se dibuja **una sola vez** a la resolución de la pantalla (idealmente con color de 16 bits, RGB_565, si se ve bien) y se reutiliza.
  - Estrellas fugaces: **un solo meteorito a la vez**, invalidando solo su rectángulo (`invalidate(left, top, right, bottom)`), nunca la pantalla entera por cuadro.
  - **Apagado automático** de la animación si los cuadros por segundo bajan de un umbral (por ejemplo, de ~20) durante unos segundos.
  - Sin sombras, sin degradados a pantalla completa en cada cuadro, sin capas con transparencia a pantalla completa.
  - La primera versión de la interfaz debe traer una línea de **diagnóstico con memoria y cuadros por segundo** (hay un ejemplo en la pantalla provisional de B, con `Diag.memoryLine()` de `core`), para que Maycol mande una foto con números reales.
- Fondo espacial con `Canvas`, pocas estrellas (menos si `lowRam`), 30 cuadros por segundo.
- Sin blur, sin imágenes más grandes que la pantalla, sin animaciones infinitas aparte del fondo, listas perezosas.
- Todo usable solo con flechas y OK, foco siempre visible.
- Miniaturas/portadas: una sola caché de ~6 MB que expongo con `core.cover(url, px)` (real desde T1j, ver 2.3); no uses Glide/Coil.

## 7. Guardadas
- La tele tiene **8 GB en total** (el sistema ya usa buena parte). Límite por defecto: el menor entre **512 MB** y **el 20 % del espacio libre**; opciones 128 / 256 / 512 / 1024 MB.
- Nunca deja menos de **600 MB libres** en la tele.
- Al llegar al límite no borra nada solo: `STORAGE_FULL` y la UI ofrece "borrar la más antigua". (512 MB ≈ 125 canciones de ~4 MB.)
- Cuentan dentro del límite: audio, letra y partes separadas. (Real desde T1i; detalles en 2.2.)

## 8. Traducción de letras con IA (T1r, v0.18)

La tele puede mostrar, debajo de cada línea de la letra, su traducción al español (solo texto, sin karaoke; también los coros). Usa **Gemini** (API REST `generateContent`) con las reglas de traducción de Maycol (voz masculina del cantante, "chica/nena" para la dedicada, no cambiar el sentido, rima suave; viven en `core/.../translate/TranslatePrompt.kt`, versión `VERSION`). La traducción corre **dentro del núcleo de la tele** (sirve sin celular).

**API (`MusicTvCore`, todo nuevo, nada cambió):**
- `val translation: StateFlow<TranslationState>`.
- `setTranslationEnabled(Boolean)` — prende/apaga (se recuerda). Apagada no hace ningún pedido.
- `setTranslationKey(String?)` — guarda la llave de Gemini (de https://aistudio.google.com/apikey) en la tele; `null` o vacía la borra. Nunca se devuelve ni va al log; la UI solo ve `hasKey`. Formato inválido → evento `BAD_MESSAGE`.
- `setTranslationModel(String?)` — avanzado; `null` = automático (`gemini-3.5-flash-lite`; si no existe, `gemini-3.1-flash-lite`, y luego el alias `gemini-flash-lite-latest`).
- `retryTranslation()` — repite tras un error.

**`TranslationState`**: `enabled`, `hasKey`, `status`, `trackId`, `lines`, `message`, `model`.
- `status`: `"off"` (apagada) · `"no_key"` (prendida pero falta la llave: la UI debe pedirla) · `"waiting"` (esperando la letra) · `"loading"` (traduciendo; tarda unos segundos) · `"ready"` · `"none"` (esta canción no tiene letra que traducir) · `"error"` (mira `message`; además sale un `CoreEvent.Error` con `TRANSLATE_FAILED`, `TRANSLATE_KEY_BAD` o `TRANSLATE_LIMIT`).
- `lines` (solo con `ready`): **mismo largo y orden que `LyricsState.lines`** — la línea `i` de la letra se traduce en `translation.lines[i]` (las de coro, `bg=true`, también). Si el nivel es `"plain"`, va una por cada línea de `LyricsState.plain.split("\n")`. Una línea sin nada que traducir viene como `""`. **Siempre comprueba `translation.trackId == lyrics.trackId` antes de mostrarla.**
- Sale de la caché de disco (150 canciones máx., por huella de la letra: si cambias de fuente de letra se vuelve a traducir) y se pide **una sola vez por canción**, en un único pedido con todas las líneas.
- La traducción **no se anima con el karaoke**: es un texto fijo por línea; resáltala junto con su línea.

**Por el celular (Claude A)**, dos mensajes nuevos de 4.3 (con `n` opcional, ambos responden):
| Mensaje | Efecto |
|---|---|
| `{"t":"translate","on":true}` | Prende/apaga. Responde `{"t":"translateOk","on":true}`. `on` que no es booleano → `BAD_MESSAGE`. |
| `{"t":"translateKey","key":"AIza…"}` | Guarda la llave en la tele (así Maycol la pega en el celular y no escribe con el control). `key:""` la borra. Responde `{"t":"translateKeyOk","hasKey":true}` (la llave jamás vuelve). `key` que no es texto → `BAD_MESSAGE`. |
Los errores de traducción llegan al celular como cualquier otro `{"t":"error"}`. La llave viaja por la red local en claro (igual que todo el protocolo) y en la tele se guarda en la memoria privada de la app (no cifrada).

**Cupo y costo:** la capa gratis de Gemini tiene límite por día y por proyecto (según lo que vi en foros, ~500 pedidos/día con Flash-Lite y mucho menos con Flash; las cifras oficiales cambian: verifícalas en AI Studio). Una canción = 1 pedido, y las repetidas salen de la caché.

**Lo que NO pude comprobar:** que el nombre de modelo por defecto exista hoy en la API (la documentación de Google de nov. 2026 recomienda `gemini-3.5-flash-lite` para proyectos nuevos; por si acaso hay otras dos opciones y `setTranslationModel`; los modelos 2.5 no se usan porque ya solo los puede usar quien los usaba antes), el formato exacto de la respuesta con un modelo real (el código acepta el arreglo JSON limpio o envuelto en ```), la calidad de las traducciones, que Gemini no bloquee ciertas letras (se pide `BLOCK_NONE` en las 4 categorías) y la velocidad en la tele real.

## Cambios
- v0.19 (2026-12-20): **T1s (pedidos de Claude C).** (1) `related()`/autoplay: canción equivalente en YT Music cuando suena un video + mezcla `RD<id>` filtrada a canciones (2.4); sin cambio de firmas. (2) Listas celular↔tele (4.5b): mensaje `playlist` en los dos sentidos, `playlistOk`, `CoreEvent.PlaylistReceived(name, tracks)` y `MusicTvCore.sendPlaylist(name, tracks): Int`. **Agregado, nada cambió** (quien implemente `MusicTvCore` aparte de `FakeMusicTvCore`, que ya lo trae, debe agregar `sendPlaylist`). Probado con redes/respuestas falsas: flujo de relacionados (semilla, filtro, completar, fallas, límite) y listas por un celular real-protocolo (válidas, inválidas, 300 con textos largos, 301, ida y vuelta con el plugin). **NO comprobado:** que NewPipe devuelva la mezcla `RD<id>` hoy (`getPlaylistExtractor(watch?v=ID&list=RDID)`; si falla se cae solo a lo de T1o), qué tan "del mismo estilo" sale con Cuco real, ni que el filtro de canciones deje pasar solo canciones (es una heurística: duración 1–10 min + título sin pinta de reacción/podcast; los videos musicales oficiales entran).
- v0.18 (2026-12-19): **T1r (traducción de letras).** Sección 8. Agregado (nada cambió): `MusicTvCore.translation`, `setTranslationEnabled/Key/Model`, `retryTranslation`, `TranslationState`; errores `TRANSLATE_FAILED/KEY_BAD/LIMIT`; mensajes del celular `translate` y `translateKey`. Probado con una red falsa (formato del pedido, reglas, 404 de modelo→siguiente, 429, 403, 400 de llave, bloqueo, cantidad de líneas distinta con reintento, caché, cambio de canción en medio, plain, celular).
- v0.17 (2026-12-19): **T1q (diagnóstico de PLAYBACK_FAILED).** Sin cambios de firmas. El `message` del evento `Error` con código `PLAYBACK_FAILED` ahora termina con el detalle de qué falló: `"No pude reproducir esa canción. [vOS opus 130k: ERROR_CODE_IO_BAD_HTTP_STATUS HTTP 403; web opus 130k: … HTTP 403]"` (formato `vOS`=cliente visionOS, `web`=cliente web; y el código HTTP que dio YouTube). **Para C:** que la pantalla muestre ese `message` completo (o al menos el final entre corchetes) en `PLAYBACK_FAILED` y `YT_FAILED`, en vez de solo el texto fijo, para poder diagnosticar con una foto.
- v0.16 (2026-12-19): **T1p (hito 12 del celular).** Mensaje nuevo `stemAbort` → `stemAborted` (4.3). Nada más cambia en la API de `api/`. Aclaraciones: en `{"t":"volume","v":N}` el `v` es el volumen; el límite real es 500 mensajes por segundo (la sección 4.6 decía 80). Probado con el plugin real del celular (`TvLink.kt`, hito 12) en un PC por TCP: emparejar, comandos, `lyricsOk`, reconexión, `BAD_TOKEN`, subida de partes con cancelación y subida inmediata después de cancelar.
- v0.15 (2026-12-19): **T1o** (pedidos de Claude C). Sin firmas nuevas ni cambiadas, solo valores nuevos: `related()` y autoplay → solo canciones de YT Music (`isSong=true`), fallback a videos si queda vacía; coros/palabras con su espacio; `LyricsOption` con `id="auto"`, `source="Automática"`, `level="auto"` (primera de la lista) y `chooseLyrics(.., "auto")` (ver 5.1); portadas de Guardadas en disco (`<id>.cover`, cuentan en el límite), `cover()` las lee del disco primero (2.3). Además `app/proguard-rules.pro` (`-dontwarn java.beans.**`, `javax.script.**`, `jdk.dynalink.**`) y `.github/workflows/build.yml` (gradle con hasta 3 intentos y `sleep 20`, por el error 409 de GitHub) ya vienen en el zip. `FakeMusicTvCore` sin cambios de comportamiento.
- v0.14 (2026-12-19): **T1n — elegir la letra.** API nueva: `LyricsOption`, `lyricsOptions(track)`, `chooseLyrics(trackId, optionId)` (sección 5.1). Nada de lo anterior cambió. `FakeMusicTvCore`: `lyricsOptions` = lista vacía, `chooseLyrics` no hace nada.
- v0.13 (2026-12-19): **T1m — el primer intento ya no falla.** Si la primera lectura de YouTube de una canción falla por lenta/rara (`YT_FAILED`/`YT_NETWORK`), el núcleo **reintenta una vez en silencio** (sigue `buffering`, sin evento de error) antes de avisar; `YT_BLOCKED`, `YT_UNAVAILABLE` y `YT_NO_AUDIO` NO se reintentan. Además ~1,5 s después de abrir la app "calienta" YouTube en segundo plano (una lectura de prueba, ~1 MB). Efecto para la UI: un error de reproducción ahora puede tardar ~1 s más en aparecer. API sin cambios.
- v0.12 (2026-12-19): **T1l — paso 5, partes separadas (voz / música).** `StemReceiver` (recibe, valida y guarda las partes que sube el celular: una a la vez, SHA-256, tope 25 MB, sin restos si falla), `setStem` real (cambia de archivo en el mismo punto y respetando pausa), `stemsAvailable`/`stem` reales, la elección se mantiene entre canciones, `StemsReceived`, partes de canciones sin guardar limitadas a las 6 más recientes. El servidor aguanta hasta 500 mensajes por segundo (antes 80) por los trozos de subida. API de `api/` sin cambios. Sección 4.7 nueva. Probado en un PC con TCP real (45 comprobaciones nuevas: subir, oír, pausa, mantener elección, parte ilegible, hash malo, seq salteado, BUSY, cortes, recorte de las 6 más recientes, sin espacio); NO con Android real ni con partes reales del celular (el formato real —.m4a del celular— no se pudo probar con ExoPlayer).
- v0.11 (2026-12-18): **T1k — paso 4, emparejar y controlar desde el celular.** Paquete `core/pair/` (`PairingHub` servidor TCP con hilos propios, `DeviceStore` con solo el hash del token, `NsdAnnouncer`), `startPairing/stopPairing/revokeDevice/revokeAll/unlockPairing` reales, `state`/`queue` al celular, comandos del celular, errores reenviados, completado de título/artista cuando el celular manda solo el id, reloj de 500 ms que sigue con la pantalla oculta si hay celular. Nuevo código `TOO_MANY_CLIENTS`. API de `api/` sin cambios. Sección 4.6 nueva. Probado en un PC con conexiones TCP reales a 127.0.0.1 (87 comprobaciones: emparejar, token, comandos, validación, letras, revocar, 5 celulares, 2 a la vez, bloqueo global con reloj controlado, límites de tamaño, tiempos de espera); NO con Android real, ni con una red Wi-Fi real, ni con el NSD de verdad.
- v0.10 (2026-12-18): **T1j — búsqueda estilo Metrolist + portadas** (pedido de Maycol). `Track.isSong` (campo nuevo con valor por defecto: el código de C sigue compilando), `search` = canciones de YouTube Music primero y luego videos, `MusicTvCore.cover(url, sizePx)` y `ThumbCache`. **Esto SÍ obliga a C a agregar `cover` a su pantalla** para ver las portadas (el núcleo falso ya la implementa devolviendo `null`). Código `TOO_MANY_CLIENTS` reservado para el paso 4. Probado en un PC con piezas falsas; el filtro `MUSIC_SONGS` de NewPipeExtractor NO se pudo verificar contra la biblioteca real ni contra YouTube (ver riesgos).
- v0.9 (2026-12-16): **T1i — paso 3, Guardadas** (SavedStore: descarga en trozos con Range, cancelar sin dejar restos, límite de espacio, piso de 600 MB libres, reproducir sin internet, letra guardada con la canción) y **`LyricsLine.agent`/`bg`** (pedido de Maycol). API: `LyricsLine` gana dos campos con valor por defecto (el código de C sigue compilando sin cambios); nada más cambió en `api/`. Sección 2.2 nueva; sección 5 ampliada. Probado en un PC con piezas falsas de Android y un servidor HTTP local que simula YouTube (~30 comprobaciones nuevas de Guardadas); NO con Android de verdad ni con YouTube real.
- v0.8 (2026-12-15): **T1h — paso 2, letras.** `core/lyrics/` (`LyricsSource` con 8 fuentes y búsqueda progresiva, `LyricsStore`, limpieza de título), `lyrics` real en `MusicTvCoreImpl`, `onPhoneLyrics` para el paso 4, LRC enhanced. La API (`api/`) NO cambió: C no tiene que tocar nada (ya maneja `loading`/`none`/`plain` y muestra `source`/`provider`). Sección 5 reescrita. Núcleo + letras compilados con el compilador de Kotlin en un PC y probados con ~130 comprobaciones usando piezas falsas de Android y de internet (no con Android de verdad).
- v0.7 (2026-12-15): **T1g — paso 1, reproducción real** (ExoPlayer + NewPipeExtractor v0.27.1, solo audio): `MusicTvCoreImpl`, `TvPlayer`, `PlaybackService` real (MediaSessionService), `CoreProvider` devuelve el núcleo real; código `NOT_READY`; sección 2.1. La API (`api/`) NO cambió salvo la constante `Err.NOT_READY`: C no tiene que tocar nada. Gradle: `android.useAndroidX=true`, media3 1.11.1, NewPipeExtractor, desugaring; reglas R8 nuevas. Sigue SIN COMPILAR.
- v0.6 (2026-12-15): integrada la `ui/` de Claude C (C3: `MainActivity.kt` + `Vistas.kt`, vistas puras, sin dependencias nuevas; reemplaza la pantalla provisional de B). Tema del manifest: `Theme.Material.NoActionBar.Fullscreen`. Sin cambios en el protocolo ni en la API. Sigue SIN COMPILAR: lo confirma el primer build de GitHub.
- v0.5 (2026-12-15): T1e — `com.google.zxing:core:3.5.3` en `ui` (QR); el workflow ahora genera DOS APK: `MusicTV-debug` y `MusicTV-release` (optimizado con R8, firmado con la llave de debug pública de Android; es el que hay que probar para medir velocidad y memoria reales); caché de Gradle. **Aviso para C:** el APK release usa R8: no usar reflexión para encontrar clases de la interfaz; si C agrega una librería, avisar para ver si necesita reglas en `app/proguard-rules.pro`.
- v0.4 (2026-12-14): datos reales de la tele (Android 14, 4 núcleos, Mali-450, 8 GB): manifest con `PlaybackService` `mediaPlayback` y `POST_NOTIFICATIONS`; Guardadas por defecto 512 MB (opciones 128–1024 MB, piso de 600 MB libres); pedido gráfico para C; `Diag.memoryLine()` y línea de memoria + cuadros/s en la pantalla provisional.
- v0.3b (2026-12-14): T1c — esqueleto del proyecto: módulos `:app`, `:core`, `:ui`; `CoreProvider.get(context)` (devuelve el núcleo falso por ahora); la clase de arranque debe ser `com.musictv.ui.MainActivity` (hoy provisional, de B). Sin cambios en el protocolo.
- v0.3 (2026-12-14): `lyrics` hasta 512 KB; validación estricta de `id` (`BAD_ID`); `LOCKED` global + `unlockPairing()`; cola completa en la API y el protocolo (`queue`, `enqueue`, `playNext`, `dequeue`, `move`, `playIndex`, `clearQueue`, `autoplay`, `playList`, `QUEUE_FULL`); leídos los Términos de LiriQo.
- v0.2 (2026-12-14): la búsqueda vuelve a ser real en la tele (`search`, `related`) además de poder hacerse desde el celular. La UI (C) decide el teclado en pantalla; el núcleo solo recibe el texto.
- v0.1 (2026-12-14): contrato inicial (API, protocolo, errores, presupuestos). Interfaz Kotlin en `core/…/api/` + núcleo falso.
