# WTM Custom Sight — Android project

This repository contains an Android/Kotlin project and a GitHub Actions workflow that builds a **debug APK**.

## Project layout

The Gradle project at the repository root is the canonical project used by CI:

- `app/` — Android application module
- `build.gradle.kts` — root Gradle plugin declarations
- `settings.gradle.kts` — project settings
- `.github/workflows/main.yml` — automated debug build

There is also an older nested copy under `OverlayButtonProject/OverlayButtonProject/`. Changes intended for the automated build should be made in the root project unless that nested copy is deliberately being maintained too.

## Build an APK on GitHub

1. Open the **Actions** tab.
2. Select **Build APK**.
3. Choose **Run workflow** to start a build manually, or push a commit to the default branch.
4. Open the completed workflow run.
5. Download the `WTM-Custom-Sight-debug` artifact.

The artifact is a debug build for testing, not a Play Store release. A successful workflow run is required before treating the APK as build-verified.

## Local build

With JDK 17, Android SDK, and Gradle 8.7 available, run:

```bash
gradle assembleDebug --no-daemon
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Notes

- Keep source changes in a dedicated branch and review them before merging.
- Do not commit signing keys, passwords, access tokens, or other secrets.
- Test on a device after each build; CI compilation alone does not verify runtime behavior.
