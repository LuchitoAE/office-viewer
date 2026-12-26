# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Estado

Existe un visor PDF en un solo módulo `:app`: abrir con SAF o desde otra app (`ACTION_VIEW`), contraseña, recientes, última posición de lectura y búsqueda de texto. Se actualiza desde los releases de `LuchitoAE/office-viewer` (público). Aún no hay DOCX. `PLAN.md` recoge el alcance, la comparativa de motores y el roadmap.

## Comandos

Java 21 está en `~/.local/share/jdks/temurin-21` y el SDK en `~/Android/Sdk`. Los shells ya definen `JAVA_HOME` y `ANDROID_HOME`; si faltan, exportarlos.

```bash
./gradlew assembleDebug   # APK en app/build/outputs/apk/debug/app-debug.apk
./gradlew lintDebug
./gradlew testDebugUnitTest --tests "*RecentsTest.jsonRoundTrip"   # sin --tests, todos
./gradlew installDebug    # con teléfono o emulador conectado
emulator -avd officeviewer  # Android 16; `android9` es el mínimo soportado; está en ~/Android/Sdk/emulator/ (fuera del PATH)
```

## Publicar una versión

1. Subir `appVersion` en `app/build.gradle.kts` (única fuente; `versionCode` se calcula) y hacer commit en `main`.
2. `scripts/release.sh "Notas"`: ejecuta tests y lint, firma, crea el tag, hace push y publica el release. Las notas se muestran en el diálogo de actualización.

La clave de firma está en `~/.config/office-viewer/`, fuera del repo; se firma en local, no en CI. Sin ella no se puede actualizar la app instalada: no regenerarla nunca. Para probar el actualizador, instalar un release compilado con `-PappVersion=0.0.1`. El debug usa el sufijo `.debug` y no busca actualizaciones solo.

## Código actual

`UpdateViewModel` consulta el último release (automático una vez al día), descarga el APK, verifica el `digest` SHA-256 que da la API de GitHub y lo entrega a `PackageInstaller`.


`ViewerViewModel` es dueño del `PdfDocument` y de un único `ViewerState`; todo cambio de estado pasa por `replaceState`, que cierra el documento anterior. `ViewerApp` pinta ese estado con `PdfViewer` de `androidx.pdf`, cuya API Compose es experimental.

`modernPdfRenderer` separa los dos motores de `androidx.pdf`. Por debajo de Android 11 + extensión 13 de S no hay búsqueda ni contraseñas, y las peticiones deben ir de una en una (`limitedParallelism(1)`) o las páginas salen deformadas. Probar los cambios del visor también en `android9`.

La posición de lectura es el punto del PDF en el centro de la pantalla, no la primera página visible, para que no se desplace al reabrir. Solo entran en recientes los archivos cuyo permiso se puede conservar (`takePersistableUriPermission`).

AGP 9 trae Kotlin integrado: no aplicar `org.jetbrains.kotlin.android`. El `classpath` de `build.gradle.kts` iguala su versión a la del plugin de Compose.

## Qué es

App Android nativa para ver documentos de oficina, offline y de uso personal, distribuida por GitHub Releases con actualizador propio. Orden de formatos: PDF, luego DOCX, después XLSX/PPTX. La edición llega más tarde, empezando por anotaciones en PDF.

## Arquitectura propuesta

Stack: Kotlin 2.x, Jetpack Compose + Material 3, Hilt, Room, DataStore, Coroutines/Flow, WorkManager, OkHttp + kotlinx.serialization, Coil. `minSdk 28` (lo exige `androidx.pdf`), `targetSdk 36`.

Aún sin aplicar salvo Compose. Multi-módulo previsto: `:app`, `:core:*` (model, document, data, designsystem, network, updater) y `:feature:*` (library, pdf, docx, settings).

- **Motores como plugins**: `:core:document` define el contrato `DocumentHandler`, que declara los tipos que abre (`canHandle`) y sus capacidades (`VIEW`, `SEARCH`, `ANNOTATE`, `EDIT`). Añadir un formato es crear un módulo y registrarlo en DI. La UI se activa según capacidades, no según formato, para poder cambiar de motor (p. ej. a LibreOfficeKit) sin reescribir la app.
- **PDF**: Jetpack PDF (`androidx.pdf`, beta), que ya incluye anotaciones y formularios. Sustituye al render propio de `PLAN.md`.
- **DOCX**: parser OOXML (ZIP + XML) con render nativo, partiendo del lector de [OAF](https://github.com/PremPoddar/OAF) (Apache 2.0, conservar su atribución); se busca buena fidelidad en documentos comunes, no total.

## Restricciones

- Procesamiento local, sin anuncios, analítica ni servicios de terceros. El permiso `INTERNET` es solo para el actualizador.
- Acceso a archivos mediante SAF con permisos persistentes; sin permisos amplios de almacenamiento.
- No modificar el documento original por defecto: las ediciones van a una copia o sidecar.
- Render nativo: evitar WebView / PDF.js.
- Evitar dependencias AGPL (MuPDF, ONLYOFFICE); preferir Apache 2.0, BSD o MIT (LibreOfficeKit es MPL-2.0).
- Todos los releases deben firmarse con la misma keystore, o Android rechazará la actualización. La keystore nunca va en el repo.

## Decisiones pendientes

Consultar al usuario antes de asumirlas (`PLAN.md` §10): XLSX o PPTX después de DOCX, idiomas de la UI y licencia del código. El nombre "Office Viewer" y el `applicationId` `dev.aquino.officeviewer` son definitivos.
