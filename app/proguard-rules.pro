# OpenCV is used through JNI. Keep its Java API and native entry points.
-keep class org.opencv.** { *; }
-dontwarn org.opencv.**

# Keep services and activities declared in the manifest.
-keep class com.subwayautopilot.service.AutopilotAccessibilityService { *; }
-keep class com.subwayautopilot.service.AutopilotService { *; }
