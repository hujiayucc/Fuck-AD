user_zero_ready() {
    unlocked=$(cmd user is-user-unlocked 0 2>/dev/null | tr -d '\r')
    [ "$unlocked" = "true" ] && [ -d "$APP_DATA_DIR" ] && return 0
    ce_available=$(getprop sys.user.0.ce_available 2>/dev/null)
    case "$ce_available" in
        1|true) [ -d "$APP_DATA_DIR" ] && return 0 ;;
    esac
    [ -r "$CONFIG_FILE" ]
}

wait_until_system_ready() {
    while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ]; do
        sleep 5
    done
    while ! user_zero_ready; do
        sleep 5
    done
}

cleanup_pid() {
    if [ -f "$PID_FILE" ] && [ "$(cat "$PID_FILE" 2>/dev/null)" = "$$" ]; then
        rm -f "$PID_FILE"
    fi
}

pid_matches_daemon() {
    pid="$1"
    [ -n "$pid" ] || return 1
    [ -r "/proc/$pid/cmdline" ] || return 1
    tr '\000' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -Fq "$0 __daemon_child"
}

start_watchdog() {
    if [ -f "$PID_FILE" ]; then
        old_pid=$(cat "$PID_FILE" 2>/dev/null)
        if is_positive_decimal "$old_pid" && pid_matches_daemon "$old_pid"; then
            return 0
        fi
        rm -f "$PID_FILE"
    fi

    # Never remove another in-flight launcher's lock.
    mkdir "$LOCK_DIR" 2>/dev/null || return 1

    nohup /system/bin/sh "$0" __daemon_child >/dev/null 2>&1 &
    child_pid=$!
    echo "$child_pid" > "$PID_FILE.tmp.$$"
    mv "$PID_FILE.tmp.$$" "$PID_FILE"
    rmdir "$LOCK_DIR" 2>/dev/null
}

stop_watchdog() {
    [ ! -d "$LOCK_DIR" ] || return 1
    [ -f "$PID_FILE" ] || return 0
    old_pid=$(cat "$PID_FILE" 2>/dev/null)
    is_positive_decimal "$old_pid" || return 1
    if pid_matches_daemon "$old_pid"; then
        kill "$old_pid" 2>/dev/null || return 1
        attempts=0
        while pid_matches_daemon "$old_pid"; do
            [ "$attempts" -lt 6 ] || return 1
            sleep 1
            attempts=$((attempts + 1))
        done
    fi
    [ "$(cat "$PID_FILE" 2>/dev/null)" != "$old_pid" ] || rm -f "$PID_FILE"
}
