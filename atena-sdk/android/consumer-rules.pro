# kotlinx.serialization keeps its generated serializers; nothing else needs a rule.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class **$$serializer { *; }

# Ktor's debug detector references java.lang.management, which Android does not
# ship. The code path is unreachable on Android, so the missing classes are safe.
-dontwarn java.lang.management.**
-dontwarn io.ktor.util.debug.**
-dontwarn org.slf4j.**
