# Rules for shrinking the release build. Use these to keep code that is only found by name.

# Example from Android's template. It doesn't match anything in this app.
-keepclassmembers class fqcn.of.javascript.interface.for.webview {
   public *;
}

# Keep line numbers so crash reports are readable.
-keepattributes SourceFile,LineNumberTable

# Hide the real file names in crash reports.
-renamesourcefileattribute SourceFile

# Old LDAP code that Android does not have and the app does not use.
-dontwarn org.spongycastle.jce.provider.X509LDAPCertStoreSpi
-dontwarn org.spongycastle.x509.util.LDAPStoreHelper

# Security libraries OkHttp can use, but this app does not include.
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
