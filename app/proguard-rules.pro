-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list

-keep,allowoptimization public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

-keep @interface com.hujiayucc.hook.annotation.Run { *; }
-keep @interface com.hujiayucc.hook.annotation.RunJiaGu { *; }
# AppList scans the original package and reads annotations. Keep the class names and
# Kotlin object entry points, while allowing R8 to shrink unrelated implementation members.
-keep,allowoptimization @com.hujiayucc.hook.annotation.Run class * {
    <init>();
    public static final *** INSTANCE;
}
-keep,allowoptimization @com.hujiayucc.hook.annotation.RunJiaGu class * {
    <init>();
    public static final *** INSTANCE;
}

-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*