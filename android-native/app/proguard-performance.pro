# SPDX-License-Identifier: AGPL-3.0-or-later
# The native library resolves these class and method names through JNI.
-keep class app.concat.editor.ConcatNative { *; }
-keep class app.concat.editor.profile.ProfileNativeBridge { *; }
-keep class app.concat.editor.BKCatCredentials { *; }
-keep class app.concat.editor.BKCatCredentialPolicy { *; }
-keep class app.concat.editor.BKCatRuntime { *; }
-keep class app.concat.editor.BKCatRuntimePolicy { *; }

# EngineFactory deliberately loads the native bridge by its fixed class name.
-keep class app.concat.editor.engine.NativeEngineBridge {
    public <init>(android.content.Context);
}

# UniFFI and JNA discover native symbols/callback layouts reflectively.
-keep class uniffi.concat_mobile.** { *; }
-keep class com.sun.jna.** { *; }

# JNA also contains a desktop-only AWT bridge. Android never calls it.
# Keep missing-type exclusions limited to the four reported desktop types.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window

# Native speech JNI names and configuration fields are an ABI.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class app.concat.editor.ChineseCaptionRuntime { *; }
-keep class app.concat.editor.ChineseCaptionRecognizer { *; }
-keep class app.concat.editor.ChineseCaptionPunctuation { *; }

# Embedded yt-dlp + FFmpeg fallback runtime (youtubedl-android) and transitive JARs.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.yausername.** { *; }
-dontwarn com.yausername.**
-dontwarn org.tukaani.xz.**
-dontwarn java.beans.ConstructorProperties
-dontwarn java.beans.Transient
-dontwarn org.w3c.dom.bootstrap.DOMImplementationRegistry
