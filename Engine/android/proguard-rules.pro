# Preserve readable production traces while shrinking and optimizing reachable code.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep,allowoptimization class com.rustedwarfare.reforge.android.AndroidLauncher
-keep,allowoptimization class com.rustedwarfare.reforge.client.BootstrapScreen
-keep,allowoptimization class com.rustedwarfare.reforge.core.sim.SimulationContext

# No inlining newer platform calls into unguarded startup code.
-keep class com.rustedwarfare.reforge.android.AndroidPlatformBridge { *; }

# Native registration, descriptor types and callbacks reached from the graphics libraries.
-keepclasseswithmembers,includedescriptorclasses class com.badlogic.gdx.** { native <methods>; }
-keep class com.badlogic.gdx.backends.android.AndroidApplication { public <init>(); }
-keep class com.badlogic.gdx.backends.android.AndroidGraphics
-keep class com.badlogic.gdx.backends.android.AndroidGL20 { *; }
-keep class com.badlogic.gdx.graphics.g2d.Gdx2DPixmap { *; }
-keep class com.badlogic.gdx.graphics.g2d.freetype.FreeType** { *; }
-keep class com.badlogic.gdx.utils.BufferUtils { *; }
-keepclassmembers class com.badlogic.gdx.graphics.Pixmap { *; }

# Preserve names and fields for declarative content and option records.
-keepclassmembers class com.rustedwarfare.reforge.core.content.** { <fields>; }
-keepclassmembers class com.rustedwarfare.reforge.client.assets.PackVariantKey$* { <fields>; }
