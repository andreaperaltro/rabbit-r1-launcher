# the pages call these by name
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
# JavaMail finds its providers and content handlers by class name
-keep class com.sun.mail.** { *; }
-keep class javax.mail.** { *; }
-keep class javax.activation.** { *; }
-keep class com.sun.activation.** { *; }
# certificates of the Wi-Fi photo page
-keep class org.bouncycastle.cert.** { *; }
-keep class org.bouncycastle.operator.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.awt.**
-dontwarn javax.security.sasl.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
# readable crash logs
-keepattributes SourceFile,LineNumberTable
-dontobfuscate
