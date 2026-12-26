# PDFBox-Android refers to an optional JPEG 2000 codec that is not bundled.
# Clinora only extracts PDF text with PDFBox; scanned pages use Android's PdfRenderer.
-dontwarn com.gemalto.jp2.**
-dontwarn com.gemalto.jpeg2000.**

# streaming callback is called from native code
-keep interface com.clinora.app.TokenListener { *; }
-keepclassmembers class * implements com.clinora.app.TokenListener { *; }
