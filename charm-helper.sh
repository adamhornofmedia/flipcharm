#!/system/bin/sh
# Muse Charm's cover helper. Runs on the phone as the shell user (started by install.sh
# over adb), because Samsung lets only the shell open an app on the cover screen from
# the background. It does one thing: when the app leaves the file "come_back", it opens
# the charm on the cover display. It stops at the next restart of the phone.
#
#   sh charm-helper.sh <cover display id>
PKG=ai.musecharm.flip
DIR=/sdcard/Android/data/$PKG/files
COVER=${1:-1}
PIDFILE=/data/local/tmp/charm-helper.pid

echo $$ > "$PIDFILE"
n=0
while :; do
    if [ -e "$DIR/come_back" ]; then
        rm -f "$DIR/come_back"
        am start --display "$COVER" -n "$PKG/.CoverActivity" >/dev/null 2>&1
    fi
    # Heartbeat, so the app knows the helper is there.
    n=$((n + 1))
    if [ $n -ge 10 ]; then n=0; [ -d "$DIR" ] && touch "$DIR/helper_alive"; fi
    sleep 0.4
done
