# 6PIN Android — Milestone 1 Baseline

## Scope

This report records the original repository verification before any application rebranding or backend changes. Repository: `joelinthechat-max/6PIN-Android`; baseline commit: `a012ce59ad3838d4fa90c0e899cf4c59774abb6f` (`Bump version to 8.39.2`).

## Repository audit

The repository is the current Signal Android multi-module codebase. The main application project is `:Signal-Android` (source directory `app`), with core, library, feature, demo, build-logic, and test/benchmark modules. Dependency wiring is provider-based in `AppDependencies`, `ApplicationDependencyProvider`, and `NetworkDependenciesModule`; no Dagger/Hilt/Koin integration was found.

Signal-specific infrastructure currently includes the Signal REST/service APIs, authenticated and unauthenticated WebSockets, FCM wake/fetch handling, Signal-hosted Maven repositories, libsignal, Signal storage/CDN/CDSI/SVR/SFU endpoints, registration/captcha services, and Signal-specific configuration in `app/build.gradle.kts`, `app/static-ips.properties`, and `lib/libsignal-service`. No Supabase dependency or configuration exists in the baseline.

The baseline also contains upstream calling/WebRTC-related components. They were not changed during Milestone 1; 6PIN calling infrastructure remains outside the requested initial release scope.

## Compatibility

- Gradle wrapper: 9.6.0.
- Android Gradle Plugin catalog/plugin classpath: 9.4.0.
- Kotlin: 2.2.20.
- Java/JVM target: 21.
- Compile SDK: 37 (published local platform used: 37.0).
- Target SDK: 36.
- Minimum SDK: 23.
- Build Tools: 36.0.0.
- NDK: 28.0.13004108.

The sandbox initially had a Java 21 runtime without `javac`; OpenJDK 21 JDK was installed locally. An Android SDK was then provisioned locally with API 37.0 and Build Tools 36.0.0. The generated `local.properties` is ignored and was not committed.

## Commands executed

```text
./gradlew assembleDebug testDebugUnitTest --stacktrace --no-daemon
./gradlew :Signal-Android:assemblePlayProdDebug :Signal-Android:testPlayProdDebugUnitTest --stacktrace --no-daemon --max-workers=2
./gradlew :Signal-Android:assemblePlayProdDebug :Signal-Android:testPlayProdDebugUnitTest --stacktrace --no-daemon --no-configuration-cache --max-workers=2
```

The first command failed during task creation because the runtime lacked `JAVA_COMPILER`. The second command reached the Android build but failed before task execution when no Android SDK was configured. After provisioning the toolchain, the final command compiled and packaged the app, then failed in Robolectric unit tests.

## Results

### Package result

The final baseline run generated all five Play Prod Debug APK outputs under `app/build/outputs/apk/playProd/debug/`, including arm64-v8a, armeabi-v7a, x86, x86_64, and universal packages. This confirms the original application can be packaged in this environment.

### Unit-test result

The final baseline run discovered 6,083 tests, with 3,281 failures, 0 errors, and 37 skipped tests. The failures consistently report:

```text
java.lang.UnsatisfiedLinkError:
no conscrypt_openjdk_jni-linux-aarch_64 in java.library.path
```

The failure occurs while Robolectric initializes Conscrypt (`org.conscrypt.OpenSSLProvider`) on the sandbox's ARM64 host. This is an environment/native-test dependency blocker, not an observed application source compilation error. XML reports are present under `app/build/test-results/testPlayProdDebugUnitTest/`.

The Gradle configuration cache also stalled during an earlier attempt while serializing the large work graph. The final baseline verification used `--no-configuration-cache`; no repository configuration was changed to work around this.

## Status

- **Completed:** repository architecture and infrastructure inspection.
- **Completed:** Java/Android build prerequisites provisioned locally.
- **Completed:** original flavored application packaged successfully.
- **Partially completed:** original unit-test verification; blocked by ARM64 Conscrypt JNI availability.
- **Not started:** Milestone 2 rebranding.
- **Not started:** Milestone 3 Supabase integration.

No original source files were removed or modified for this baseline record. Supabase resources were not modified because the available active project (`pause-before-you-post`) does not identify itself as a 6PIN backend and the repository contains no target project reference.
