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

PACKAGES_DIR="$MODPATH/packages"

if [ -d "$PACKAGES_DIR" ]; then
    ui_print "- Excluding system app processes from module injection"
    pm list packages -s 2>/dev/null | cut -d: -f2 | while IFS= read -r pkg; do
        [ -n "$pkg" ] || continue
        [ "$pkg" = ".all" ] && continue
        : > "$PACKAGES_DIR/$pkg"
    done
fi
