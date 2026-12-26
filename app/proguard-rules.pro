# R8 shrinking & obfuscation rules for Oronix (today.honkai.oronix).
# Manifest components (Application, Activities, Service, ContentProviders) are
# kept automatically via aapt2-generated build/aapt-rules.pro.

-allowaccessmodification
-repackageclasses ''
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute Oronix

# Preserve JNI anchor class names and native method names/descriptors.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Preserve static Java callbacks invoked from native C via GetStaticMethodID.
# Verified at build time against app/jni/ by tools/verify-dex-contracts.py.

# app/jni/wayland/wl_cb.c (libwlbridge.so)
-keep class today.honkai.oronix.WaylandServer {
    static void onWindowOpen(int, java.lang.String, java.lang.String);
    static void onWindowClose(int);
    static void onWindowTitle(int, java.lang.String);
    static void onWindowAppId(int, java.lang.String);
    static void onWindowActivate(int);
    static void onWindowParent(int, int);
    static void onWindowClientSize(int, int, int);
    static void onRequestVsync(int);
    static void onPopupOpen(int, int, int, int, int, int);
    static void onPopupClose(int);
    static void onGuestClipboard(byte[]);
    static void onGuestClipboardFile(int, java.lang.String, java.lang.String);
    static void onImeState(int, int, int, int, int, int);
    static void onImeSurrounding(int, byte[], int, int, int);
    static void onImeCursor(int, int, int, int, int);
    static void onPointerLock(int, boolean);
    static void onWindowModal(int, int);
    static void onWindowDecoration(int, boolean, int, int);
    static void onWindowToplevelRequest(int, int, int, int);
    static void onWindowLimits(int, int, int, int, int);
    static void onDesktopVsyncRequest();
    static void onWmClientState(boolean, java.lang.String);
    static void onWmFocusedWinChanged(int);
    static void onWmWinAction(int, int);
    static void onWmHostAction(int, int);
    static void onWindowWmRequest(int, int, int, int);
}

# app/jni/audio/pabridge.c (libpabridge.so)
-keep class today.honkai.oronix.PulseServer {
    static void onNativeActiveStreamsChanged(boolean);
    static void onNativeActiveRecordStreamsChanged(boolean);
}

# app/jni/gamepad/gpbridge.c (libgpbridge.so)
-keep class today.honkai.oronix.GamepadServer {
    static void onNativeRumble(int, int, int, int);
}
