# sherpa-onnx: the JNI library reads config fields and constructs result objects by name
-keep class com.k2fsa.sherpa.onnx.** { *; }

# keep line numbers in crash reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# TEN VAD: libten_vad_jni.so binds these static natives by class and method name
-keepclasseswithmembernames class io.github.capsopasme.audioinput.asr.TenVad {
    native <methods>;
}
