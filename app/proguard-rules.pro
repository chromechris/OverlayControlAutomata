# Keep model/service/activity classes clean for R8
-keep class com.overlaycontrol.app.service.AutoClickAccessibilityService { *; }
-keep class com.overlaycontrol.app.service.OverlayControllerService { *; }
-keep class com.overlaycontrol.app.ui.ProjectionPermissionActivity { *; }
-keep class com.overlaycontrol.app.ui.VisualTeachActivity { *; }
-keep class com.overlaycontrol.app.model.** { *; }
