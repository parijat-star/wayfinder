# Copyright 2026 The Wayfinder Authors
# SPDX-License-Identifier: Apache-2.0

# Optional JDK / Java EE classes referenced by smbj (Kerberos SPNEGO), dcerpc (Java RMI),
# and mbassador (Jakarta EL filters) that do not exist in Android's bootclasspath.
# Wayfinder uses NtlmAuthenticator on Android and never invokes SPNEGO or EL message filters.
-dontwarn org.ietf.jgss.**
-dontwarn java.rmi.**
-dontwarn javax.el.**
-dontwarn javax.activation.**

# Preserve source file names and line numbers for readable crash stack traces in release builds.
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# MBassador dispatches SMBJ connection and session lifecycle events via runtime @Handler reflection.
-keep class net.engio.mbassy.** { *; }
-keepclassmembers class ** {
    @net.engio.mbassy.listener.Handler <methods>;
}

# SMBJ, ASN.1, DCERPC, and Bouncy Castle JCA crypto providers instantiated reflectively for SMB2/3.
-keep class com.hierynomus.** { *; }
-keep class com.rapid7.client.dcerpc.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-dontwarn org.bouncycastle.**

# ML Kit (common / text-recognition / entity-extraction) transitively depends on
# firebase-components 16.1.0, work-runtime 2.7.0, and room-runtime 2.2.5, whose legacy
# consumer rules use bare `-keep class ...` without `<init>()`. Under R8 full mode,
# omitting `<init>()` strips reflective default constructors on WorkDatabase_Impl
# (crashing WorkManagerInitializer at launch), InputMerger subclasses, and ML Kit's
# Firebase ComponentRegistrar implementations.
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep class * extends androidx.work.InputMerger {
    <init>();
}
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    <init>();
}

# Apache Commons Net DefaultFTPFileEntryParserFactory supports reflective LIST parser lookup via Class.forName().
-keep class org.apache.commons.net.ftp.parser.* extends org.apache.commons.net.ftp.FTPFileEntryParser {
    public <init>();
    public <init>(org.apache.commons.net.ftp.FTPClientConfig);
}

# Apache Commons Compress ExtraFieldUtils instantiates ZipExtraField subclasses via reflection.
-keep class org.apache.commons.compress.archivers.zip.* implements org.apache.commons.compress.archivers.zip.ZipExtraField {
    public <init>();
}

# Root mode starts RootHelper.main by class name through `su` + app_process (see data/RootFileSystem.kt).
-keep class com.droid.wayfinder.data.RootHelper {
    public static void main(java.lang.String[]);
}
