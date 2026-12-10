# App-specific R8 rules for release builds. Hilt, Room, Media3, OkHttp, Tink and
# kotlinx.serialization ship their own consumer rules.

# Readable release stack traces (AI DJ logs, crash reports) without keeping class names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
