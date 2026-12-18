#!/bin/bash
# Nainstaluje Muse Charm do Galaxy Z Flip5 připojeného přes USB a spustí ho na vnějším displeji.
#
#   ./install.sh                  # instalace + spuštění
#   ./install.sh mgst_…           # totéž, uloží token SDK a rovnou otevře párování
#   COVER_DISPLAY=0 ./install.sh  # když se UI neobjeví na vnějším displeji, zkus jiné číslo displeje
#   AS_HOME=1 ./install.sh        # nastaví Muse Charm jako launcher (domovskou aplikaci) telefonu
set -euo pipefail
cd "$(dirname "$0")"

PKG=ai.musecharm.flip
APK=app/build/outputs/apk/debug/app-debug.apk
TOKEN="${1:-}"

command -v adb >/dev/null || { echo "Chybí adb: brew install android-platform-tools"; exit 1; }
[ -f "$APK" ] || ./gradlew -q assembleDebug

echo "Čekám na telefon (USB ladění musí být zapnuté a na telefonu povolené)…"
adb wait-for-device
adb get-state | grep -q device

echo "Instaluji…"
adb install -r -g "$APK" >/dev/null

# Spouštění UI ze služby (po restartu, po pádu) a běh bez uspávání.
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow
adb shell cmd deviceidle whitelist +$PKG >/dev/null
# Device admin with only "force lock": the charm keeps the screen on, so it locks the phone
# itself after a few idle minutes (only when a PIN, pattern or fingerprint is set).
adb shell dpm set-active-admin ai.musecharm.flip/.LockAdmin >/dev/null 2>&1 || true
adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow || true

# Volitelně jako launcher: tlačítko Domů a gesto zpět vrátí talisman, nic jiného displej nezabere.
if [ "${AS_HOME:-0}" = "1" ]; then
  adb shell cmd package set-home-activity $PKG/.CoverActivity >/dev/null && echo "Nastaveno jako launcher."
fi

# Vnější displej: Samsung ho hlásí jako druhý vestavěný displej (obvykle 1).
DISPLAY_ID="${COVER_DISPLAY:-}"
if [ -z "$DISPLAY_ID" ]; then
  if adb shell dumpsys display | grep -qE 'mDisplayId=1\b'; then DISPLAY_ID=1; else DISPLAY_ID=0; fi
fi
echo "Spouštím na displeji $DISPLAY_ID…"

EXTRAS=()
if [ -n "$TOKEN" ]; then EXTRAS=(--es sdk_token "$TOKEN" --ez pair true); fi
adb shell am start --display "$DISPLAY_ID" -n $PKG/.CoverActivity ${EXTRAS[@]+"${EXTRAS[@]}"} >/dev/null

echo
echo "Hotovo. Na vnějším displeji by měl být jantarový talisman."
if [ -n "$TOKEN" ]; then
  echo "Párování je otevřené 10 minut. Na DRUHÉM telefonu v aplikaci Muse:"
  echo "  Nastavení → Zařízení → Režim pro vývojáře → Povolit komunitní zařízení"
  echo "  Nastavení → Zařízení → +  → vyber MuseGadget…"
fi
