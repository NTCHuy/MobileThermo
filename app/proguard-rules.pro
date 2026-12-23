-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

-keep class androidx.core.content.FileProvider { *; }
-keepclassmembers enum com.mobilethermo.physics.ChirpBand { *; }

-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
