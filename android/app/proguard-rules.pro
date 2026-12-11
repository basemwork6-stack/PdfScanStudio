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
