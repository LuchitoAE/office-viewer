# Office Viewer

App Android nativa para leer documentos en el teléfono, sin anuncios ni nube. Por ahora abre PDF; DOCX es lo siguiente.

- Recientes y última posición de lectura
- Búsqueda de texto y PDF con contraseña (Android 11 o superior, según las actualizaciones del sistema)
- Tema claro y oscuro
- Se actualiza desde los releases de este repositorio; es lo único para lo que usa internet

## Instalar

Descarga el APK del [último release](https://github.com/LuchitoAE/office-viewer/releases/latest) y ábrelo en el teléfono. Requiere Android 9 o superior.

## Compilar

Con JDK 21 y el SDK de Android 37.2:

```bash
./gradlew assembleDebug
```
