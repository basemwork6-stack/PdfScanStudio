# ONNX Runtime uses JNI: keep its Java API intact
-keep class ai.onnxruntime.** { *; }
# PDFBox loads fonts/filters/resources by name
-keep class com.tom_roush.** { *; }
-dontwarn com.gemalto.jp2.**
-dontwarn org.bouncycastle.**
-dontwarn java.awt.**
-dontwarn javax.**
-dontwarn org.apache.**
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
# Tesseract / Leptonica JNI (OCR)
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }
# Word/Excel/PowerPoint editor: called from the page
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
