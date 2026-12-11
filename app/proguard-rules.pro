# The app is tiny and has no reflection; keep components referenced from the
# manifest plus the accessibility service configuration explicit.
-keep class com.youcef.boxremote.MainActivity { *; }
-keep class com.youcef.boxremote.KeyRemapService { *; }
-keep class com.youcef.boxremote.RemoteServerService { *; }
-keep class com.youcef.boxremote.BootReceiver { *; }
-dontwarn android.**
