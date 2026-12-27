# Google Play Store Release Checklist

This Android project (`com.overlaycontrol.app`) is structured for Google Play publishing (minSdk 26, targetSdk 36, compileSdk 36, zero native `.so` libs so it is automatically 16 KB page-size compliant, edge-to-edge ready, zero `INTERNET` permission).

## Before Uploading to Play Console

1. **Customize Package ID (optional)**:
   - Update `applicationId` and `namespace` in `app/build.gradle.kts` to your own reverse-domain identifier (e.g., `com.yourstudio.overlaycontrol`).
2. **Create a Release Upload Keystore** (replace `signingConfig = signingConfigs.getByName("debug")`):
   ```powershell
   keytool -genkey -v -keystore upload-keystore.jks -keyalg RSA -keysize 2048 -validity 10000 -alias upload
   ```
   Wire `signingConfigs.create("release")` using `upload-keystore.jks` (never commit the `.jks` or passwords!).
3. **Host Privacy Policy**:
   - Edit the contact email in `PRIVACY_POLICY.md`, host it at a public HTTPS URL (e.g., GitHub Pages or your site), and paste that URL in Play Console → *App content → Privacy policy*.
4. **Complete Play Console Declarations**:
   - **Data Safety**: Declare **No data collected** and **No data shared** (no `INTERNET` permission).
   - **Accessibility API Declaration**:
     - Select core functionality: *User-initiated screen tap automation / macro utility*.
     - Explain clearly that `canRetrieveWindowContent="false"` and that a prominent in-app disclosure dialog (`MainActivity.showAccessibilityDisclosureAndOpenSettings()`) is shown before redirecting to Android Settings.
     - Attach a short screen recording (unlisted YouTube link) showing: (a) launching the app, (b) seeing the prominent disclosure dialog, (c) enabling the Accessibility Service, (d) placing a Watch Zone & Auto-Click target, and (e) starting/stopping automation.
   - **Foreground Service Declaration**:
     - Select `mediaProjection` (user-initiated circular graphic change detection) and `specialUse` (persistent floating overlay control bar with user-visible notification & Close button).
5. **Upload the AAB**:
   - Generated at `app/build/outputs/bundle/release/app-release.aab` (after signing with your upload keystore).
6. **Store Listing Assets**:
   - 512×512 PNG app icon
   - 1024×500 PNG feature graphic
   - At least 2 phone screenshots showing the dashboard, floating overlay circles, and node inspector.
