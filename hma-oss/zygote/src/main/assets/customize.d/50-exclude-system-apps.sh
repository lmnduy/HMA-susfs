#!/system/bin/sh
# ABK RKP_VB_STATE_ABK: exempt system app processes from ZygoteLoader injection.
#
# The module scope uses ".all" for the global Conscrypt API hook, but system app
# processes (SystemUI, Settings, MiuiSecurityCenter, ...) should not receive this
# module's DEX at all.  ZygoteLoader's package markers use XOR semantics: with
# ".all" present, a package file means EXCLUDED.  Generate those markers from the
# installed system package list at module install time.  system_server itself is
# handled by ZygoteLoader's preServerSpecialize path and is intentionally not
# affected by the app package markers.
#
# IMPORTANT: do not create a marker named "android".  ZygoteLoader's package test
# is an XOR with ".all": an "android" marker excludes system_server from DEX
# injection, leaving HMA's system service inactive.

PACKAGES_DIR="$MODPATH/packages"

if [ -d "$PACKAGES_DIR" ]; then
    ui_print "- Excluding system app processes from module injection"
    rm -f "$PACKAGES_DIR/android"
    pm list packages -s 2>/dev/null | cut -d: -f2 | while IFS= read -r pkg; do
        [ -n "$pkg" ] || continue
        [ "$pkg" = ".all" ] && continue
        [ "$pkg" = "android" ] && continue
        : > "$PACKAGES_DIR/$pkg"
    done
fi
