# Lockstitch

Java bytecode project built with ASM and Gradle. The scaffold targets Java 17.

With a JDK installed, run `./gradlew test` (or `gradlew.bat test` on Windows).
The wrapper downloads Gradle on first use. The smoke test uses ASM to read a
class file compiled by the build.
