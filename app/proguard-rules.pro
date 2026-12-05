# JNI: hev's native code registers natives on this exact class and method names.
-keep class hev.htproxy.** { *; }
-keepclasseswithmembernames class * { native <methods>; }

# JSch uses reflection to load its algorithms.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.slf4j.**
-dontwarn org.apache.logging.log4j.**
-dontwarn com.sun.jna.**
-dontwarn org.bouncycastle.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.kerberos.**
-dontwarn java.lang.management.**
-dontwarn sun.misc.**

# Profile / config enums are stored by name.
-keepclassmembers enum * { *; }

# Do not fail the release build on warnings from optional libraries.
-ignorewarnings
