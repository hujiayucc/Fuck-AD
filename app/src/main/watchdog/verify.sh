timestamp_is_new() {
    timestamp_value="$1"
    baseline_value="$2"
    attempt_started_at="$3"
    is_positive_decimal "$timestamp_value" || return 1
    decimal_ge "$timestamp_value" "$attempt_started_at" || return 1
    if is_positive_decimal "$baseline_value"; then
        decimal_gt "$timestamp_value" "$baseline_value" || return 1
    fi
    return 0
}

wait_for_service_rebind() {
    attempt_started_at="$1"
    baseline_connected_at="$2"
    baseline_heartbeat_at="$3"
    previous_service_pid="$4"
    verification_start=$(elapsed_seconds) || return 1
    verification_elapsed=0
    if is_positive_decimal "$previous_service_pid"; then
        STATUS_PREVIOUS_SERVICE_PID="$previous_service_pid"
    else
        STATUS_PREVIOUS_SERVICE_PID=0
    fi
    STATUS_VERIFICATION_ELAPSED_SECONDS=0

    while [ "$verification_elapsed" -le "$REBIND_VERIFY_TIMEOUT_SECONDS" ]; do
        daemon_authorized || { STATUS_REASON="cancelled"; return 1; }
        settings_lock_renew || {
            STATUS_REASON="settings_lock_lost"
            STATUS_ATTEMPT_FINISHED_AT=$(now_ms)
            return 1
        }
        observe_service || { STATUS_REASON="unknown"; return 1; }
        STATUS_VERIFICATION_ELAPSED_SECONDS="$verification_elapsed"
        if observed_service_healthy &&
            timestamp_is_new "$observed_last_connected_at" "$baseline_connected_at" "$attempt_started_at" &&
            timestamp_is_new "$observed_heartbeat" "$baseline_heartbeat_at" "$attempt_started_at"; then
            if is_positive_decimal "$STATUS_PREVIOUS_SERVICE_PID" && [ "$observed_service_pid" != "$STATUS_PREVIOUS_SERVICE_PID" ]; then
                STATUS_REASON="verified_pid_changed"
            else
                STATUS_REASON="verified_connection_refreshed"
            fi
            STATUS_ATTEMPT_FINISHED_AT=$(now_ms)
            return 0
        fi
        [ "$verification_elapsed" -ge "$REBIND_VERIFY_TIMEOUT_SECONDS" ] && break
        sleep "$REBIND_VERIFY_POLL_SECONDS"
        verification_now=$(elapsed_seconds) || return 1
        verification_elapsed=$((verification_now - verification_start))
    done

    observe_service || { STATUS_REASON="unknown"; return 1; }
    STATUS_VERIFICATION_ELAPSED_SECONDS="$verification_elapsed"
    STATUS_ATTEMPT_FINISHED_AT=$(now_ms)
    if [ "$observed_bound" != "true" ]; then
        STATUS_REASON="verify_bound_timeout"
    elif [ "$observed_binding" = "true" ]; then
        STATUS_REASON="verify_binding_timeout"
    elif [ "$observed_crashed" = "true" ]; then
        STATUS_REASON="verify_crashed"
    elif ! is_positive_decimal "$observed_service_pid"; then
        STATUS_REASON="verify_pid_timeout"
    elif ! timestamp_is_new "$observed_last_connected_at" "$baseline_connected_at" "$attempt_started_at"; then
        STATUS_REASON="verify_connection_timeout"
    elif ! timestamp_is_new "$observed_heartbeat" "$baseline_heartbeat_at" "$attempt_started_at"; then
        STATUS_REASON="verify_heartbeat_timeout"
    else
        STATUS_REASON="verify_health_timeout"
    fi
    return 1
}
