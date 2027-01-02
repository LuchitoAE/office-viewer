# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Estado

App en un solo módulo `:app` que abre PDF, Word (.docx, .doc), Excel (.xlsx, .xls) y PowerPoint (.pptx) con SAF o desde otra app (`ACTION_VIEW`), con recientes, última posición y búsqueda. Word, Excel y los textos de PowerPoint se editan y los PDF se anotan; todo se guarda en una copia. Se actualiza desde los releases de `LuchitoAE/office-viewer` (público). `PLAN.md` recoge el alcance, la comparativa de motores, el roadmap y los límites conocidos.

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

La clave de firma está en `~/.config/office-viewer/`, fuera del repo; se firma en local, no en CI. Sin ella no se puede actualizar la app instalada: no regenerarla nunca. Para probar el actualizador, instalar un release compilado con `-PappVersion=0.0.1`; tras publicar, esperar más de un minuto, porque la API de GitHub se cachea. El debug usa el sufijo `.debug` y no busca actualizaciones solo.

## Código

**Flujo.** `ViewerViewModel` es dueño del `OpenDocument` (`Pdf`, `Word`, `Excel`, `PowerPoint`) y de un único `ViewerState`; todo cambio de estado pasa por `replaceState`, que cierra el documento anterior. `ViewerApp` elige la pantalla según el tipo. El tipo sale del MIME, luego de la extensión y, si faltan, del contenido (`sniffType`). Cerrar o abrir otro pasa por `unlessUnsaved`, que pide confirmación si hay cambios.

**Añadir un formato**: entrada en `DocumentType`, MIME en el manifest, subclase de `OpenDocument`, su pantalla y las ramas `when` que señale el compilador.

**PDF** (`PdfScreen`): `PdfViewer` de `androidx.pdf`, cuya API Compose es experimental. `modernPdfRenderer` separa sus dos motores. Por debajo de Android 11 + extensión 13 de S no hay búsqueda ni contraseñas, y las peticiones deben ir de una en una (`limitedParallelism(1)`) o las páginas salen deformadas.

**Anotaciones en PDF**: las de `androidx.pdf` exigen la extensión 18 de S, que ni el emulador con Android 16 tiene; por eso son propias y valen para todos. `PdfMarks` guarda las marcas en coordenadas de la página tal como se ve; `MarkLayer` (`PdfMarkUi`) las dibuja encima del visor y, al anotar, captura los gestos (un dedo marca, dos mueven). Al resaltar se ajusta al texto con `getSelectionBounds`; sin motor moderno o sin texto (escaneos) pone una franja recta. `writeMarks` (`pdf/`, PdfBox-Android, solo para esto) las añade como anotaciones estándar en un guardado incremental que conserva los bytes originales, salvo que el índice venga roto (`hasIndex`): entonces reescribe el archivo, o se perderían fuentes o marcas. Los textos (`NoteMark`) se guardan como FreeText con Helvetica: solo alfabeto latino (`unwritable`). Las nuestras llevan la clave `OfficeViewerMark`: al reabrir, `liftMarks` las saca a un PDF temporal (`base`) para que se puedan borrar.

**Guardar copias**: `CopySession` y `saveCopy` son comunes a los formatos que se editan.

**Borrador**: mientras hay cambios, `keepDraft` guarda una copia en `filesDir/draft` (`DraftStore`) y al arrancar se ofrece recuperarla. Se entera por `CopySession.revision`: todo lo que influya en ese getter debe ser estado de Compose, o el borrador se queda atrás sin avisar. Un formato nuevo va en `draftOf`, y su `draft()` debe poder escribirse mientras se sigue editando.

**Formatos antiguos** (`legacy/`): `readNow` detecta la firma OLE y `modernize` convierte .doc y .xls a un .docx o .xlsx temporal con Apache POI; a partir de ahí todo es igual que en los nuevos, y las copias salen en el formato nuevo. POI solo se usa aquí. En release, R8 le cambia los nombres: la regla `-keepnames` de `proguard-rules.pro` es imprescindible y los tests no lo detectan.

**Word**: `docx/` está adaptado de [OAF](https://github.com/PremPoddar/OAF) (Apache 2.0): conservar la cabecera de atribución y anotar en ella los cambios. Los que no la llevan (`WordContent`, `VerifiedCopy`) son propios. Se adapta al ancho de la pantalla; no hay páginas. `DocBody` es inmutable y lo que no se modela viaja como XML original en cada `Run`, para no perderlo al guardar.

**Edición de Word** (`WordSession`): un párrafo a la vez, en un campo cuyo texto empieza por un carácter invisible (`MARK`); que desaparezca es la única señal fiable de "retroceso al principio". El teclado puede avisar tarde desde el campo anterior, así que todo cambio lleva `inputKey` y se ignora si no coincide: sin eso se duplica o borra texto. La barra de formato (`WordEditBar`) usa menús sin foco para no cerrar el teclado. Los párrafos con objetos no se editan (`canEdit`). `verifiedCopy` relee lo escrito antes de entregarlo.

**Excel** (`xlsx/`, propio): muestra los valores que Excel dejó calculados; solo calcula al abrir las fórmulas que vienen sin resultado. Las hojas se leen con SAX por su tamaño. `NumberFormat` interpreta los códigos de formato. `SheetScreen` dibuja en un `Canvas` solo lo visible; las posiciones van en píxeles de Excel (96 ppp), independientes del zoom.

**Edición de Excel** (`ExcelSession`): cada cambio pasa por `InputReader` (interpreta lo escrito según el idioma) y `Recalculator`, que recalcula solo lo que depende de él. `Evaluator` lanza `NotCalculable` ante cualquier duda: la fórmula queda pendiente (`value` null, se ve `=…`), nunca con un valor inventado; la copia pide a Excel recalcular al abrir. Insertar o borrar filas (`RowShift`) mueve las referencias de todo el libro y crea otro archivo de partida (`Stage`); si no es seguro, lanza `RowsBlocked`. Los formatos se añaden a los estilos del libro (`CellFormats`). `writeXlsx` reescribe solo las etiquetas de las celdas cambiadas, siempre a partir del archivo original (`source`), y deja el resto del XML letra por letra; `verifiedXlsx` relee la copia. Una función nueva va en `Evaluator.call`, `ARITY`, `SPANISH` y, si es posterior a 2007, `RECENT` (`Formula.kt`).

**PowerPoint** (`pptx/`, propio): `readPptx` entrega un `Deck` con todo ya resuelto y en puntos; la herencia (figura → diseño → patrón → tema) y los grupos se aplanan al leer. `Geometry` calcula las figuras con las fórmulas de Office, que están en `resources/pptx/shapes.xml` (de Apache POI, reducido). `ChartReader` convierte los gráficos en figuras normales. Nada de esto usa Android, así que se prueba con tests unitarios. `SlidePainter` dibuja en un `Canvas` nativo; el texto se reparte a 8 veces su tamaño porque `StaticLayout` redondea a píxeles, y `androidFont` estrecha las fuentes para imitar a las de Office. Lo que no se sabe dibujar es `Shape.Missing` y se avisa en su sitio.

**Edición de PowerPoint** (`SlidesSession`): cada texto editable lleva en `source` qué `txBody` de su diapositiva es. `PptxFile.edit` cambia ese XML con `BoxText`, que conserva el formato letra a letra, y vuelve a leer solo esa diapositiva. `write` relee la copia y compara textos y formato.

**Posición de lectura**: en PDF es el punto en el centro de la pantalla, no la primera página visible, para que no se desplace al reabrir. Solo entran en recientes los archivos cuyo permiso se puede conservar (`takePersistableUriPermission`).

**Actualizador**: `UpdateViewModel` consulta el último release (automático una vez al día), descarga el APK, verifica el `digest` SHA-256 que da la API de GitHub y lo entrega a `PackageInstaller`.

AGP 9 trae Kotlin integrado: no aplicar `org.jetbrains.kotlin.android`. El `classpath` de `build.gradle.kts` iguala su versión a la del plugin de Compose.

## Probar

En un Xiaomi, `adb shell input` exige activar «Depuración USB (Ajustes de seguridad)»; el zoom con dos dedos necesita root (`sendevent`), así que solo se prueba en emulador. Probar los cambios de pantalla en los dos emuladores: `android9` ha destapado fallos que no salen en Android 16. Medir la fluidez en release, porque debug va unas cuatro veces más lento. Probar también en release: un fallo del lector de fórmulas solo salía optimizado y en Android 16. Para `Evaluator`, comparar sus resultados con los guardados en los `.xlsx` del corpus de POI (deben coincidir todos salvo `TODAY`/`NOW`). Para los lectores, el corpus de `test-data/` de Apache POI (`document`, `spreadsheet`, `slideshow`) trae cientos de archivos difíciles; los que se rechazan deben ser solo los corruptos, cifrados o con DOCTYPE. Muchos .pptx traen `docProps/thumbnail.jpeg`, la primera diapositiva dibujada por PowerPoint: sirve de referencia. Para guardar PDF, `test/pdfs` de pdf.js: contrastar las copias con otro motor (`pypdfium2`), no solo con PdfBox.

## Qué es

App Android nativa para ver documentos de oficina, offline y de uso personal, distribuida por GitHub Releases con actualizador propio. `minSdk 28` (lo exige `androidx.pdf`).

## Siguiente

La v0.9.0 está terminada en `main` y probada en los dos emuladores, pero sin publicar ni probar en el teléfono del usuario. Falta, en este orden: probarla ahí por USB y publicarla con `scripts/release.sh`. Después, que elija: ideas sin proponer aún son contraseñas de Office, .ppt, e insertar columnas en Excel.

La arquitectura multi-módulo con `DocumentHandler`, Hilt y Room de `PLAN.md` §7 no se ha aplicado: con un módulo y cuatro formatos no hace falta.

## Restricciones

- Procesamiento local, sin anuncios, analítica ni servicios de terceros. El permiso `INTERNET` es solo para el actualizador.
- Acceso a archivos mediante SAF con permisos persistentes; sin permisos amplios de almacenamiento.
- No modificar el documento original por defecto: las ediciones van a una copia o sidecar.
- Render nativo: evitar WebView / PDF.js.
- Evitar dependencias AGPL (MuPDF, ONLYOFFICE); preferir Apache 2.0, BSD o MIT (LibreOfficeKit es MPL-2.0).
- Todos los releases deben firmarse con la misma keystore, o Android rechazará la actualización. La keystore nunca va en el repo.

## Decisiones pendientes

Consultar al usuario antes de asumirlas (`PLAN.md` §10): idiomas de la UI y licencia del código propio. El nombre "Office Viewer" y el `applicationId` `dev.aquino.officeviewer` son definitivos.
