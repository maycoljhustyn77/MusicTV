# Reglas de R8 para MusicTV (APK release).
# Si R8 se queja de una clase que "falta" (Missing class), el error trae el archivo build/outputs/mapping/release/missing_rules.txt
# con las líneas -dontwarn sugeridas: se agregan aquí abajo, de a una, sabiendo por qué.

# --- NewPipeExtractor (paso 1 de MusicTV): reglas oficiales de su README para Rhino ---
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**
# Los textos de "hace 3 días" se cargan por nombre de clase (reflexión), R8 no los vería usados
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
# Anotaciones y librerías opcionales que algunas dependencias nombran pero no traen: solo avisos, no errores
-dontwarn com.google.re2j.**
-dontwarn org.jspecify.annotations.**
-dontwarn edu.umd.cs.findbugs.annotations.**
-dontwarn net.jcip.annotations.**
-dontwarn javax.annotation.**
# Clases de Java de escritorio que NewPipeExtractor/Rhino nombran pero Android no trae (arreglo de Maycol, GitHub las marcaba como faltantes)
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**

# --- Nuestro código ---
# La API pública que ve la interfaz no se usa por reflexión; R8 puede tocarla sin problema.
# Los servicios y actividades los conserva solo el AndroidManifest.
