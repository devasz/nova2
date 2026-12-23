# Room entities/DTOs
-keep class id.nova2.agent.telemetry.** { *; }
# CBOR payload classes kept minimal; kotlinx not used
-dontwarn org.conscrypt.**
-keep class org.conscrypt.** { *; }
-dontwarn com.google.errorprone.annotations.**
