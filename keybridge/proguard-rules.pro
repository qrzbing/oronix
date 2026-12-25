# R8 shrinking & obfuscation rules for Oronix KeyBridge companion APK.
# Manifest components (KeyBridgeSetupActivity, KeyBridgeAccessibilityService,
# KeyBridgeIpcService) are kept automatically via aapt2-generated aapt-rules.pro.

-allowaccessmodification
-repackageclasses ''
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute KeyBridge
