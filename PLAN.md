# Plan y contexto — Suite Office para Android (visor de documentos)

> Documento de contexto y planificación. El estado real está en §11.
> Fecha: 2026-12-26
> Directorio del proyecto: `/home/aquino/Proyectos/Proyecto_apk_suite_office`

---

## 1. La idea

Crear una **app Android nativa** (APK) para abrir y visualizar archivos de oficina y PDF:

- `.pdf`
- `.docx` (y a futuro `.doc`)
- `.xlsx` (y a futuro `.xls`)
- `.pptx` (y a futuro `.ppt`)
- Más adelante, otros formatos (ODF, RTF, etc.)

Objetivos:

- Que sea **fluida y ligera** (experiencia nativa, no una web envuelta).
- **Offline y privada** (procesamiento local, sin subir documentos a la nube).
- **Uso personal**, sin fines económicos; el código se publica en GitHub.
- **Crecimiento incremental**: empezar por PDF, luego DOCX, luego el resto, sacando versiones que la propia app pueda detectar y actualizar.
- **A futuro: edición** (primero anotaciones/resaltados en PDF, luego edición básica de Office).
- Sin anuncios ni telemetría; sin dependencia de servicios de terceros.

---

## 2. Decisiones ya tomadas por el usuario

1. **Edición**: a futuro, sí; primero visor y luego se habilita edición.
2. **Estrategia**: construcción propia por partes, con arquitectura preparada para actualizaciones e incorporación de nuevos formatos/motores.
3. **Prioridad de formatos**: primero **PDF**, luego **DOCX**, el resto puede esperar.
4. **Distribución**: repositorio en GitHub + releases; actualización desde la propia app; uso personal. Repo preferiblemente público (o privado si conviene, evaluado más abajo).
5. **Experiencia**: hay experiencia en Android, sin preferencia cerrada de stack (se recomienda el estándar moderno).

---

## 3. Panorama: ¿ya hay opciones hechas?

| App | Licencia | Pros | Contras |
|---|---|---|---|
| **LibreOffice Viewer** | Open source (MPL-2.0) | Renderiza con el motor real de LibreOffice: docx, xlsx, pptx, odt, pdf (Poppler). Offline y privado | Edición experimental, UI poco pulida |
| **Collabora Office** | Open source | Basado en LibreOfficeKit, más pulido, permite editar | Pesada |
| **ONLYOFFICE** | AGPL-3.0 | Buena fidelidad, editor completo | En Android es un shell WebView, no nativo |
| **WPS / Microsoft 365 / Google Drive** | Cerradas | Funciona todo, gratis para ver | Ads, suscripción para editar, telemetría/nube |
| **Visores PDF** (Xodo, Acrobat, MuPDF) | Mixto | Maduros | Solo PDF |

Conclusión: para "ver" ya hay solución; el hueco real es un **visor propio, ligero, offline, sin ads y con UI moderna**, que podamos ampliar a edición.

---

## 4. El triángulo de decisión técnica

No se puede tener a la vez **100% nativo + fidelidad total en Office + APK ligero**. Hay que elegir por formato:

### 4.1 PDF (lo más nativo y de mayor fidelidad)

- `PdfRenderer` de Android (API 21+), basado en PDFium por debajo.
- **Android 15 (API 35)** amplía `PdfRenderer`: búsqueda de texto, selección, contraseñas, anotaciones y scroll rápido.
- `PdfRendererPreV` expone las APIs de Android 15 en **API 30–34**.
- **Jetpack PDF (`androidx.pdf`)**: `pdf-viewer`, `pdf-compose`, formularios, anotaciones, `EditablePdfViewerFragment`. En **1.0.0-beta01 (ago-2026)**, aún beta y con APIs experimentales; conviene evaluarlo (spike) y aislarlo tras una abstracción.
- Alternativas de motor: **PDFium** (BSD, vía JNI) o **MuPDF** (AGPL o licencia comercial).
- Evitar WebView / PDF.js si se busca fluidez nativa.

### 4.2 DOCX / XLSX / PPTX (el reto real)

| Enfoque | Fidelidad | Peso APK | Esfuerzo | Notas |
|---|---|---|---|---|
| **LibreOfficeKit (LOK) vía NDK/JNI** | Alta | 100–300 MB | Alto (compilación cruzada, integración) | Base de Collabora / LibreOffice Viewer; MPL-2.0 |
| **Parser OOXML propio + render nativo** (Compose/RecyclerView) | Media; buena en documentos comunes | <30 MB | Medio | OOXML = ZIP + XML; control total y fluido; se mejora por iteraciones |
| **Apache POI / docx4j** | Datos sí, render no | Medio | Bajo/medio | POI es pesado y problemático en Android; sirven para extraer/manipular datos |
| **Híbrido WebView + JS** (docx-preview, SheetJS, PPTXjs) | Media | Ligero | Bajo | Rápido de prototipar, pero no es nativo; fluidez depende de WebView |
| **Conversión en servidor** | Alta | Ligero | Medio | Rompe offline/privacidad; costos |

Nota clave: **renderizar ≠ editar**. Editar Office con fidelidad total es otro nivel de proyecto; como visor read-only es totalmente abordable por fases.

### 4.3 Respuesta sobre fidelidad

- **PDF: alta fidelidad desde el día 1** (motor PDFium).
- **DOCX con parser propio: fidelidad buena en documentos comunes, no total.** Se cubren párrafos, estilos, negritas/cursivas/colores, alineación, listas, tablas, imágenes, hipervínculos; layouts complejos, SmartArt, gráficos, ecuaciones o columnas avanzadas se van completando por iteraciones.
- **Fidelidad total + edición Office real** solo con **LibreOfficeKit** (APK enorme y build complejo). Por eso la arquitectura trata los motores como **plugins intercambiables**: mañana se puede añadir un motor LOK sin reescribir la app.

---

## 5. Stack recomendado

- **Kotlin 2.x + Jetpack Compose + Material 3** (UI), Navigation Compose type-safe.
- **Hilt** (inyección de dependencias), **Room** (recientes, favoritos, anotaciones), **DataStore** (ajustes).
- **Coroutines + Flow**.
- **WorkManager** (comprobación periódica de actualizaciones).
- **OkHttp + kotlinx.serialization** (API de GitHub).
- **Coil** (imágenes).
- **SAF / Storage Access Framework**: `ACTION_OPEN_DOCUMENT` + permisos persistentes; `Intent` filters para MIME `application/pdf`, docx, xlsx, pptx; sin permisos amplios de almacenamiento.
- **Visor PDF**: capa de render propio con caché LRU de bitmaps, pre-render asíncrono de páginas adyacentes, `LazyColumn`/RecyclerView; evaluar `androidx.pdf` en spike para búsqueda/selección/anotaciones.
- `minSdk 26` (Android 8) o 28–30 según dispositivo objetivo; `targetSdk 36`.
- **GitHub Actions**: lint, tests, build y publicación de release firmado.

---

## 6. Actualizaciones dentro de la app desde GitHub Releases

Es totalmente viable. Flujo:

1. La app consulta `GET /repos/{owner}/{repo}/releases/latest`.
2. Compara `versionCode` del release con el instalado.
3. Muestra diálogo con changelog (notas del release) y botón "Actualizar".
4. Descarga el `.apk` adjunto con progreso y verifica su SHA-256.
5. Lo entrega con `PackageInstaller` (sesión); Android muestra la pantalla de confirmación.
6. Opcional: `WorkManager` revisa periódicamente y notifica si hay versión nueva.

### Requisitos y límites

- **No se puede instalar en silencio** (salvo root/Shizuku): el usuario confirma cada instalación.
- Permiso `REQUEST_INSTALL_PACKAGES` + activar "Instalar apps desconocidas" para la app.
- **Misma keystore de firma en todos los releases**; si cambia, Android rechaza la actualización. La keystore y sus contraseñas viven en GitHub Secrets y en backup local, nunca en el repo.
- **Repo público recomendado**: la API de releases funciona sin token. En repo privado se necesitaría un token y embeberlo en el APK es inseguro (alternativas: repo público mínimo solo para releases, u Obtainium como actualizador externo).
- GitHub Actions puede compilar y publicar el release automáticamente al empujar un tag `vX.Y.Z`.
- La API sin autenticar tiene límite de 60 peticiones/hora por IP (suficiente).

---

## 7. Arquitectura propuesta (preparada para crecer)

```text
:app
:core:model          DocumentRef, DocumentType, Capabilities (VIEW, SEARCH, ANNOTATE, EDIT)
:core:document       DocumentEngine / DocumentHandler (contrato) + registro de motores
:core:data           SAF, recientes, settings, repositorio de documentos
:core:designsystem   Tema y componentes
:core:network        Cliente GitHub Releases
:core:updater        Check, descarga, verificación SHA-256, PackageInstaller
:feature:library     Inicio: recientes, abrir archivo
:feature:pdf         Motor + UI PDF
:feature:docx        Motor + UI DOCX
:feature:settings
(futuro) :feature:xlsx, :feature:pptx, :engine:libreoffice
```

### Contrato tipo plugin

- `DocumentHandler` declara qué tipos abre (`canHandle`) y qué capacidades tiene (`VIEW`, `SEARCH`, `ANNOTATE`, `EDIT`).
- Añadir un formato = nuevo módulo + registrarlo en DI.
- La UI de edición futura se activa según capacidades.
- Las ediciones se guardan como copia o sidecar sin tocar el original por defecto (no destructivo).
- Motores intercambiables: PDF nativo / `androidx.pdf` / PDFium; Office parser propio / LibreOfficeKit.

### Principios

- Offline-first y privacidad por diseño.
- Solo permiso `INTERNET` para el actualizador; sin analítica.
- Original intacto; "Guardar copia" explícito.
- Módulos por feature para releases incrementales.

---

## 8. Roadmap por releases

> Plan original. El orden real cambió: ver §11.

| Versión | Contenido |
|---|---|
| **v0.1.0** | Fundaciones: repo, CI, firma, release automático, shell de app (inicio, SAF, recientes, intent-filters, ajustes) y **updater funcionando de punta a punta** |
| **v0.2.0** | PDF MVP: render, scroll continuo, zoom, miniaturas, índice, indicador de página |
| **v0.3.0** | PDF pro: búsqueda, selección/copia, modo oscuro, PDFs con contraseña, recordar última página, compartir/imprimir |
| **v0.4.0** | Primera "edición": resaltados/anotaciones en PDF y exportar copia (spike `androidx.pdf` editable vs PDFium/PdfBox) |
| **v0.5.0** | DOCX MVP: parser OOXML propio (ZIP+XML): párrafos, estilos, negrita/cursiva/color, alineación, listas, imágenes, tablas, hipervínculos |
| **v0.6.0+** | Mejoras de fidelidad DOCX; luego XLSX y PPTX; edición básica DOCX y/o evaluación de motor LOK |

Cada release incluye APK y notas; la app muestra esas notas en el diálogo de actualización.

---

## 9. Licencias y notas de distribución

- Licencias cómodas: Apache 2.0 (POI, PdfBox, docx4j), BSD (PDFium), MIT.
- Evitar AGPL (MuPDF, OnlyOffice) salvo aceptar sus obligaciones; LOK es MPL-2.0.
- Google está desplegando la **verificación de desarrollador** para APKs instalados fuera de Play (2026 en algunos países, 2027 global); para uso personal hay flujos alternativos, pero conviene tenerlo en cuenta en la estrategia de instalación.

---

## 10. Preguntas

Resueltas: repo público `LuchitoAE/office-viewer`; app "Office Viewer", `dev.aquino.officeviewer`; Android 9 o superior; firma en local; XLSX antes que PPTX (decidido durante el desarrollo por ser más sencillo).

Pendientes:

1. ¿Idioma de UI solo español, o español + inglés?
2. ¿Qué licencia lleva el código propio? Sin una, nadie más puede reutilizarlo.

---

## 11. Estado actual (2027-01-02)

| Versión | Contenido |
|---|---|
| v0.1.0 | PDF: lectura, búsqueda, contraseñas, recientes, última posición; actualizador |
| v0.2.0 | Lector de Word |
| v0.3.0 | Lector de Excel |
| v0.4.0 | Edición básica de Word en una copia |
| v0.5.0 | Anotaciones en PDF: resaltar, subrayar, dibujar y borrar, en una copia |
| v0.6.0 | Edición de celdas en Excel con recálculo de fórmulas, en una copia |
| v0.7.0 | Texto sobre la página en PDF; en Word, títulos, tamaño, colores, alineación, listas numeradas, tablas y reemplazar |
| v0.8.0 | Lector de PowerPoint |
| v0.9.0 | Recuperar lo no guardado; filas y formatos en Excel; textos de PowerPoint; abrir .doc y .xls |

Probado en emuladores con Android 9 y 16 y, las v0.8.0 y v0.9.0, en un teléfono con Android 13 (los cuatro formatos, los antiguos, edición, recuperación y guardado). Sin probar: Android 10–12, 14 y 15, y PDF muy grandes.

Guardado de anotaciones contrastado con 1134 PDF de prueba de pdf.js: 1104 se guardan; el resto están dañados o piden contraseña. Las copias se revisaron con PDFium.

Cálculo de Excel contrastado con el corpus de Apache POI: coinciden 27.212 fórmulas y las 24 que no son `HOY`/`AHORA` o resultados que ya venían desfasados; unas 3.000 usan funciones no cubiertas y quedan pendientes. De 345 libros, 343 se editan y guardan; openpyxl abre 337 copias y los otros 6 originales tampoco los abría. Sin comprobar en Excel de verdad.

Edición de Word contrastada con los .docx de POI: en 112 se cambia un formato, se inserta y se borra una tabla, se guarda, se deshace y se vuelve a guardar sin fallos (17 no se leen y el resto no tiene dónde insertarla); python-docx abre las 111 copias cuyo original también abría. Sin comprobar en Word de verdad. Lector de PowerPoint contrastado con el corpus de POI: abre 85 de 96 presentaciones y las otras 11 son ZIP dañados. La primera diapositiva de unas 20 se comparó a ojo con la miniatura que guarda el propio archivo.

Filas de Excel contrastadas con unos 345 libros de POI: 340 inserciones y 329 borrados correctos; 19 se rechazan a propósito (tablas, matrices, tablas dinámicas) y solo falla un libro dañado. Los formatos, en 335; 8 se rechazan y 2 fallan, uno de ellos al guardar (`style-alternate-content.xlsx`).

Textos de PowerPoint: 4.197 cajas cambiadas en las 85 presentaciones que se abren; python-pptx lee todas las copias. Sin comprobar en PowerPoint de verdad.

Formatos antiguos: se convierten 385 de 419 .xls y 136 de 159 .doc de POI. El resto tiene contraseña, es anterior a Office 97 o está dañado, salvo 4 .xls que POI no lee. 727.379 celdas comparadas con `xlrd`: 4 distintas. Los .docx resultantes los abre python-docx, pero su contenido solo se ha revisado a ojo en unos pocos. 276 archivos abiertos seguidos en emuladores, en release, sin cierres.

Las notas de texto en PDF no se han pasado por el corpus de pdf.js.

### Límites conocidos

- **General**: no abre .ppt, Office anterior a 97 ni documentos de Office con contraseña.
- **Formatos antiguos**: al convertir un .xls se pierden gráficos, imágenes, comentarios, formato condicional, validaciones y las fórmulas que apuntan a otros libros (queda su valor); las hojas de gráfico salen vacías. En un .doc se pierden encabezados, pies, figuras que no sean imágenes y cambios registrados; las notas y los cuadros de texto van al final. Se avisa al abrir en la mayoría de los casos, no en todos.
- **PowerPoint**: solo se cambian textos que ya tienen su caja; no los de gráficos, SmartArt, fórmulas ni los del diseño, y no se añaden cajas ni diapositivas. La miniatura del archivo no se actualiza. Las fuentes se cambian por las de Android, estrechadas para que el texto ocupe parecido. Sin animaciones, vídeo, sonido, sombras, notas del orador ni enlaces; las diapositivas ocultas no salen. Gráficos: barras, líneas, áreas, tartas y dispersión, con colocación propia; los 3D se ven planos y los demás tipos, como aviso. Imágenes EMF/WMF como aviso. Las tramas se ven como un color liso.
- **Anotaciones en PDF**: solo se borran las puestas con esta app; sin grosor de trazo. Los textos solo admiten alfabeto latino, sin emojis. En Android 9 y otros sin motor moderno, el resaltado es una franja recta que no se ajusta al texto. En texto escrito de lado, el subrayado sale en el extremo de las líneas.
- **Word**: no muestra encabezados, pies, notas al pie, gráficos ni SmartArt; imágenes EMF/WMF como aviso; tablas anidadas aplanadas.
- **Edición de Word**: no se editan párrafos con imágenes, campos o símbolos especiales; no se insertan imágenes, columnas ni enlaces; reemplazar se salta los párrafos que no se editan; al editar un párrafo se aceptan sus cambios registrados. Una tecla pulsada a menos de unos 100 ms de Enter puede perderse.
- **Excel**: no se pueden insertar ni borrar columnas u hojas, ni filas que corten una tabla, una matriz o una tabla dinámica; un libro sin estilos no admite formatos; las fórmulas con funciones no cubiertas quedan pendientes hasta abrir la copia en Excel; sin gráficos, imágenes, formato condicional ni comentarios; las fracciones se muestran como decimales.
