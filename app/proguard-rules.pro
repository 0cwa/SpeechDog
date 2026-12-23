# Called from native code by name.
-keepclasseswithmembernames,includedescriptorclasses class dev.notune.transcribe.engine.Native {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class im.collie.speechdog.ipc.AudioDecoderNative {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class im.collie.speechdog.ipc.WorkerLease {
    native <methods>;
}
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
