#!/system/bin/sh
# ABK STRONGBOX_MASK_MODULE_ABK: install the bundled StrongBox mask as its own Magisk/KSU module.
#
# Why a second module: the Zygisk loader can only filter by a build-time package list, and loading
# HMA's full dex in every app broke boot (4+ minutes, system_server SuspendAll timeout).  The mask
# module is tiny, carries no HMA service code and is injected everywhere, but it acts only for
# packages that the manager put into the StrongBox hiding scope.

[ -d "$MODPATH/maskmodule" ] || exit 0

MASK_DIR=/data/adb/modules/hma_strongbox_mask
rm -rf "$MASK_DIR"
mkdir -p "$MASK_DIR"
cp -af "$MODPATH/maskmodule/." "$MASK_DIR/"
chmod -R 755 "$MASK_DIR" 2>/dev/null
echo "- Installed the StrongBox mask module (takes effect after reboot)"
