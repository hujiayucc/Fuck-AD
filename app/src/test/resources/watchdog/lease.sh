# Simulate another owner changing the lock just after the first expiry read.
scenario="$1"
now_sec() { echo 1700000000; }
mkdir "$SETTINGS_LOCK_DIR" || exit 1
echo original > "$SETTINGS_LOCK_TOKEN_FILE"
case "$scenario" in
    active) echo 1700000090 ;;
    expired|renewed|replaced) echo 1699999999 ;;
    *) exit 97 ;;
esac > "$SETTINGS_LOCK_LEASE_FILE"

cat() {
    command cat "$@"
    if [ "$1" = "$SETTINGS_LOCK_LEASE_FILE" ] && [ ! -f observed ]; then
        : > observed
        case "$scenario" in
            renewed) echo 1700000090 > "$SETTINGS_LOCK_LEASE_FILE" ;;
            replaced) echo replacement > "$SETTINGS_LOCK_TOKEN_FILE" ;;
        esac
    fi
}

settings_lock_reclaim_if_expired
if [ -d "$SETTINGS_LOCK_DIR" ]; then
    printf '%s %s\n' "$(command cat "$SETTINGS_LOCK_TOKEN_FILE")" "$(command cat "$SETTINGS_LOCK_LEASE_FILE")"
else
    echo reclaimed
fi
