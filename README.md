# Office Viewer

App Android nativa para leer y editar documentos en el teléfono, sin anuncios ni nube. Abre PDF, Word (.docx y .doc), Excel (.xlsx y .xls) y PowerPoint (.pptx).

- Recientes y última posición de lectura
- Búsqueda de texto
- Word adaptado al ancho de la pantalla: estilos, listas, tablas, imágenes y enlaces; pellizca para cambiar el tamaño
- Anotaciones en PDF: resaltar, subrayar, dibujar, escribir texto y borrar; siempre en una copia, y visibles en otros programas
- Edición de Word: texto, títulos, tamaño, colores, alineación, listas, tablas y reemplazar; siempre se guarda en una copia
- Edición de celdas en Excel con recálculo de fórmulas (nombres de función en español o inglés), formatos (negrita, colores, moneda…) e insertar o borrar filas; siempre en una copia
- Excel con sus formatos, filas y columnas inmovilizadas y celdas combinadas; toca una celda para ver su contenido y su fórmula
- PowerPoint con sus diseños, figuras, tablas, imágenes, SmartArt y los gráficos más comunes; se pueden cambiar sus textos en una copia
- Si Android cierra la app con cambios sin guardar, al volver ofrece recuperarlos
- Los .doc y .xls antiguos (Office 97 a 2003) se convierten al abrirlos; sus copias se guardan como .docx y .xlsx
- En PDF, la búsqueda y las contraseñas requieren Android 11 o superior, según las actualizaciones del sistema
- Tema claro y oscuro
- Se actualiza desde los releases de este repositorio; es lo único para lo que usa internet

## Instalar

Descarga el APK del [último release](https://github.com/LuchitoAE/office-viewer/releases/latest) y ábrelo en el teléfono. Requiere Android 9 o superior.

## Compilar

Con JDK 21 y el SDK de Android 37.2:

```bash
./gradlew assembleDebug
```

## Créditos

El lector y el editor de .docx están adaptados de [OAF](https://github.com/PremPoddar/OAF), con licencia [Apache 2.0](app/src/main/assets/licenses/OAF-Apache-2.0.txt).

Las definiciones de las figuras de PowerPoint son las de [Apache POI](https://github.com/apache/poi), con licencia Apache 2.0, que también lee los .doc y .xls.

Las anotaciones en PDF se guardan con [PdfBox-Android](https://github.com/TomRoush/PdfBox-Android), con licencia Apache 2.0.
