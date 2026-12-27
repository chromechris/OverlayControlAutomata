# Privacy Policy — Overlay Control

**Effective Date:** December 25, 2026

Overlay Control ("the App") is designed for **100% on-device operation**.

## Data Collection
- **None.** Overlay Control does **not** request the `INTERNET` permission and cannot transmit any data, screen images, touch coordinates, or diagnostics to any server or third party.

## Sensitive Android Permissions & How They Are Used
1. **AccessibilityService (`BIND_ACCESSIBILITY_SERVICE`)**
   - Used solely to dispatch tap gestures (`dispatchGesture()`) at screen coordinates that you explicitly place yourself.
   - `canRetrieveWindowContent` is explicitly set to `false`: the App never reads text fields, passwords, notifications, or view hierarchies.
2. **Screen Capture (`MediaProjection`)**
   - Requested via Android's system consent prompt only when you start automation with a **Watch Zone** enabled.
   - Screen pixels are compared strictly in memory inside your configured circular radius to detect visual changes. Frames are never written to disk, recorded, or transmitted.
3. **Display Over Other Apps (`SYSTEM_ALERT_WINDOW`)**
   - Used solely to render the floating control pill, crosshair pins, and circular watch rings above other apps.
4. **Foreground Service (`specialUse` / `mediaProjection`) & Notifications (`POST_NOTIFICATIONS`)**
   - Keeps the floating overlay active and provides a persistent notification with a one-tap **Close** button.
5. **Local Storage**
   - Profiles and preferences are saved locally in app SharedPreferences or exported only to a JSON file you select via Android's system file picker.

## Contact
Replace with your developer contact email before hosting this policy publicly for Google Play Console.
