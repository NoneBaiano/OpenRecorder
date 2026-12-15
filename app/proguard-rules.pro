# Let R8 optimize across visibility boundaries and compact app classes. Android
# components declared in the manifest are preserved by the Android Gradle Plugin.
-allowaccessmodification
-repackageclasses

# RootService loads this class and its public constructor by name in another process.
-keep class com.openrecorder.app.RootCaptureService { *; }
