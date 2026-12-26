# Office Viewer

App Android nativa para leer documentos en el teléfono, sin anuncios ni nube. Abre PDF y Word (.docx).

- Recientes y última posición de lectura
- Búsqueda de texto
- Word adaptado al ancho de la pantalla: estilos, listas, tablas, imágenes y enlaces; pellizca para cambiar el tamaño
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

El lector de .docx está adaptado de [OAF](https://github.com/PremPoddar/OAF), con licencia [Apache 2.0](app/src/main/assets/licenses/OAF-Apache-2.0.txt).
