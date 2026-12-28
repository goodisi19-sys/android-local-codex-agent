# Test-only Android accessibility button instrumentation

The workflow creates a fresh API 35 x86_64 Google APIs AVD on the public GitHub runner. It checks the emulator property and ABI before modifying settings, installs only the .smoke app and its androidTest APK, enables the .smoke service and its navigation-bar shortcut on that disposable emulator, and shuts the emulator down. Do not copy fixture provisioning commands to a real phone.

The fixture is a test-APK-only Activity in the external package io.localcodex.agent.smoke.test, in a separate process; its button merely increments a visible counter. It has no production data or network code. The instrumented app's service still receives the actual Android AccessibilityButtonController callback; the test does not invoke that callback, use reflection, or call ACTION_CLICK itself. UiAutomation uses FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, requests interactive system windows and report-view-IDs, locates a unique visible enabled clickable SystemUI node com.android.systemui:id/accessibility_button, and executes a coordinate tap. If the real nav button is absent, unavailable, or ambiguous the test fails with diagnostic artifacts; it never taps a guessed coordinate or the fixture button.

Tests use the public UI-facing prepare/consume/arm methods to simulate the user's exact review (they are not an end-to-end Compose UI confirmation test). The positive tests require a real service outcome and the fixture count increment: direct button trigger and the actual external app -> Local Codex -> external app roundtrip. The latter is a release gate; Android can regenerate a window when switching tasks, in which case current strict identity policy correctly rejects but actual UI flow cannot succeed. Do not suppress that failure or weaken identity checks to claim success. Negative tests re-trigger a consumed permit, change the label in the same fixture instance, revoke the permit, and reject a sensitive visible label. Pure tests separately exercise expiry, package/window/tree mismatch and other policy checks.

Sources (Android/AOSP):
* https://developer.android.com/reference/kotlin/android/app/UiAutomation (FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, executeShellCommand, getWindows)
* https://developer.android.com/reference/kotlin/android/app/Instrumentation (getUiAutomation(flags))
* https://android.googlesource.com/platform/frameworks/base/+/master/packages/SystemUI/res/layout/menu_ime.xml (accessibility_button resource)
* https://android.googlesource.com/platform/frameworks/base/+/master/core/java/android/view/WindowManagerPolicyConstants.java (three-button navigation overlay)
* https://android.googlesource.com/platform/frameworks/base/+/master/core/java/android/provider/Settings.java (secure accessibility button targets)
* https://android.googlesource.com/platform/packages/apps/Launcher3/+/0b15d98271 (ADB syntax for nav overlay)

No emulator available in the local development environment (no Android SDK/KVM). The workflow/test source is prepared, not executed or claimed passing. A host emulator run is evidence of Android SystemUI callback and fixture action, not physical phone accessibility compatibility.
