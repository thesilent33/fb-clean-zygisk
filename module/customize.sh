#!/system/bin/sh

SKIPUNZIP=0

ui_print "***********************************************"
ui_print "  FB Clean (Zygisk Ad & Feed Blocker) v1.0.0   "
ui_print "  Target: Official Facebook arm64-v8a (API 33+)"
ui_print "***********************************************"

if [ "$ARCH" != "arm64" ]; then
  abort "! Unsupported architecture: $ARCH (arm64-v8a only)"
fi

if [ -n "$API" ] && [ "$API" -lt 33 ]; then
  abort "! Android 13+ (API 33+) is required (detected API $API)"
fi

if [ "$KSU" = "true" ]; then
  ui_print "- Environment: KernelSU / ReSukiSU ($KSU_VER_CODE)"
elif [ "$APATCH" = "true" ]; then
  ui_print "- Environment: APatch"
elif [ -n "$MAGISK_VER_CODE" ]; then
  ui_print "- Environment: Magisk ($MAGISK_VER_CODE)"
else
  ui_print "- Environment: Generic Zygisk root manager"
fi

# Non-fatal advisory check for Zygisk provider (NeoZygisk / ZygiskNext / ReZygisk / Magisk)
if [ ! -d "/data/adb/modules/zygisksu" ] && [ ! -d "/data/adb/modules/rezygisk" ] && [ ! -d "/data/adb/modules/neozygisk" ]; then
  ui_print "! Notice: Make sure NeoZygisk / Zygisk is enabled and active."
fi

ui_print "- Reminder: Ensure com.facebook.katana is NOT on NeoZygisk DenyList."

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/zygisk/arm64-v8a.so" 0 0 0644
set_perm "$MODPATH/assets/mod.dex" 0 0 0644

ui_print "- Installation complete. Re-init temp root / soft reboot to activate."
