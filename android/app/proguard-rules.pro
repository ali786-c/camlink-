# CamLink - no obfuscation rules needed for v1 (minify is off).
# Keep the JSON control-command field names intact if minify is ever enabled.
-keepclassmembers class com.zedgehost.camlink.stream.ControlCommand { *; }
