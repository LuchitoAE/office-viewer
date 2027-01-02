# PdfBox solo la usa para imágenes JPEG 2000, que aquí nunca se decodifican.
-dontwarn com.gemalto.jp2.**

# POI y log4j nombran clases de escritorio y de OSGi que Android no tiene y que aquí no se usan.
-dontwarn java.awt.**
-dontwarn javax.**
-dontwarn org.osgi.**
-dontwarn aQute.bnd.annotation.**
-dontwarn edu.umd.cs.findbugs.annotations.**

# POI busca su lista de funciones de Excel junto a esta clase, por el nombre de su paquete.
-keepnames class org.apache.poi.ss.formula.function.FunctionMetadataReader
