# Shizuku: AutoSwitch calls Shizuku.newProcess through reflection.
-keep class rikka.shizuku.Shizuku { *; }
-keep class rikka.shizuku.ShizukuRemoteProcess { *; }
-keep class moe.shizuku.server.** { *; }

# Built-in helper: started with app_process by class name, from this APK.
-keep class com.darsh.autoswitch.helper.HelperMain { public static void main(java.lang.String[]); }
-keep class com.darsh.autoswitch.helper.BtMain { public static void main(java.lang.String[]); }

# Wireless debugging client: libadb looks up Conscrypt by reflection.
-keep class io.github.muntashirakon.** { *; }
-dontwarn org.conscrypt.**
-dontwarn com.android.org.conscrypt.**
-dontwarn org.bouncycastle.**
