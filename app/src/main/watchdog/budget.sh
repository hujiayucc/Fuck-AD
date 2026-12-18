save_recovery_state() {
    publish_json "$RECOVERY_FILE" <<EOF
{
  "version": $RECOVERY_STATE_VERSION,
  "windowStartAtSeconds": $window_start,
  "recoverCount": $recover_count,
  "lastRecoverAt": $last_recover_at
}
EOF
}

load_recovery_state() {
    current_sec=$(now_sec)
    if [ -f "$RECOVERY_FILE" ]; then
        state_version=$(json_int "version" "$RECOVERY_FILE" 0)
        window_start=$(json_int "windowStartAtSeconds" "$RECOVERY_FILE" "$current_sec")
        recover_count=$(json_int "recoverCount" "$RECOVERY_FILE" 0)
        last_recover_at=$(json_int "lastRecoverAt" "$RECOVERY_FILE" 0)
    else
        state_version=0
        window_start="$current_sec"
        recover_count=0
        last_recover_at=0
    fi

    window_start=$(decimal_normalize "$window_start" 2>/dev/null) || window_start=0
    recover_count=$(decimal_normalize "$recover_count" 2>/dev/null) || recover_count=0
    if last_recover_sec=$(epoch_ms_to_sec "$last_recover_at" 2>/dev/null); then
        :
    else
        last_recover_sec=0
        last_recover_at=0
    fi

    invalid_state=false
    if [ "$state_version" != "$RECOVERY_STATE_VERSION" ] || ! is_positive_decimal "$window_start" || decimal_gt "$window_start" "$current_sec"; then
        invalid_state=true
    fi
    if is_positive_decimal "$last_recover_sec" && decimal_gt "$last_recover_sec" "$current_sec"; then
        invalid_state=true
    fi
    if [ "$invalid_state" = "true" ]; then
        window_start="$current_sec"
        recover_count=0
        last_recover_at=0
        save_recovery_state
    elif decimal_gt "$recover_count" "$MAX_RECOVER_PER_HOUR"; then
        recover_count="$MAX_RECOVER_PER_HOUR"
        save_recovery_state
    fi
}

refresh_recovery_window() {
    current_sec="$1"
    if [ $((current_sec - window_start)) -ge 3600 ]; then
        window_start="$current_sec"
        recover_count=0
        save_recovery_state
    fi
}

recovery_delay_seconds() {
    case "$recover_count" in
        0) echo 0 ;;
        1) echo 90 ;;
        2) echo 180 ;;
        *) echo 360 ;;
    esac
}
