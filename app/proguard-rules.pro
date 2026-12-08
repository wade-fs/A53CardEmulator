# Keep line numbers for crash diagnostics.
-keepattributes SourceFile,LineNumberTable

# Shizuku UserService is instantiated by class name via reflection in a separate
# privileged process and invoked over AIDL Binder IPC.
-keep class com.wade.a53_nfc_emulator.PrivilegeUserService { *; }
-keep class com.wade.a53_nfc_emulator.IPrivilegeService { *; }
-keep class com.wade.a53_nfc_emulator.IPrivilegeService$** { *; }

# Keep Shizuku client/provider/AIDL classes used across Binder IPC.
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# libspake2.so resolves Spake2Context by class name in JNI_OnLoad.
-keep class io.github.muntashirakon.crypto.spake2.** { *; }

# Keep AndroidViewModel constructors invoked reflectively by ViewModelProvider.
-keep class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}
