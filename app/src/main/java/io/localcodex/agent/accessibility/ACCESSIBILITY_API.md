# Manual, read-only accessibility preview

Manifest entry (host app adds it):

```xml
<service android:name=".accessibility.VisibleScreenPreviewService"
    android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"
    android:exported="true">
    <intent-filter><action android:name="android.accessibilityservice.AccessibilityService" /></intent-filter>
    <meta-data android:name="android.accessibilityservice" android:resource="@xml/agent_accessibility" />
</service>
```

UI flow:
1. `VisibleScreenPreviewService.openAccessibilitySettings(context)` opens Android settings for the owner to enable the service manually. The app cannot enable itself.
2. In the app, have the owner explicitly choose the exact target package, and call `prepareManualPreview(packageName)` from their tap. Then the owner opens that app and taps the Android Accessibility button within 60 seconds; choose this service in the system Accessibility shortcut settings if necessary. Only then is the currently active window read.
3. After returning to the app, `consumePreview()` returns at most one bounded preview, once, within 120 seconds. Render locally as **untrusted** data, not HTML or commands. Do not send it to cloud services or models automatically. `clearSelection()` discards any pending permission or snapshot.

The service ignores all accessibility-event contents, does not capture in the background, and has no click, text injection, back/home or other automation methods. It compares the foreground window's package against the one-time selection and blocks common system, security and financial surfaces. Password/credential/payment-like UI causes the entire capture to be discarded. Editable text and likely private strings are omitted. Class and text heuristics cannot prove arbitrary third-party UI safety, so this is deliberately a read-only, local review feature with no automatic model integration or action execution. An unavailable system accessibility button means there is no authorized capture route. Real-device verification is required; no device result is claimed.
