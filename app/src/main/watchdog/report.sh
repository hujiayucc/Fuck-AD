# 对外状态码与原因字段由客户端解析，日志去重键单独维护。
report_check() {
    case "$1" in
        unknown|interrupted|manual_check)
            STATUS_REASON="$1"
            write_status_if_needed "$1" false false -1 "$recover_count" "$last_recover_at"
            log_state "$1" "$1"
            ;;
        config_missing)
            STATUS_REASON="config_missing"
            write_status_if_needed "config_missing" false false -1
            log_state "config_missing" "daemon config missing"
            ;;
        disabled)
            STATUS_REASON="daemon_disabled"
            write_status_if_needed "disabled" false false -1
            log_state "disabled" "daemon disabled"
            ;;
        disabled_by_user)
            STATUS_REASON="disabled_by_user"
            write_status_if_needed "disabled_by_user" false false -1
            log_state "disabled_by_user" "accessibility service disabled by user"
            ;;
        healthy)
            STATUS_REASON="fresh_bound_heartbeat"
            write_status_if_needed "healthy" true true "$observed_age"
            log_state "healthy" "accessibility service healthy pid=$observed_service_pid heartbeat_age=${observed_age}s"
            ;;
        startup_grace)
            report_wait "startup_grace" "startup_grace" "waiting for framework startup"
            ;;
        recovery_backoff)
            report_wait "recovery_backoff" "recovery_backoff_$recover_count" "recovery backoff"
            ;;
        recovery_limited)
            report_wait "recovery_limited" "recovery_limited_$recover_count" "recovery limited"
            ;;
    esac
    return 0
}

report_wait() {
    STATUS_REASON="$1"
    write_status_if_needed "$1" "$service_enabled_status" "$observed_connected" "$observed_age"
    log_state "$2" "$3 connected=$observed_connected health_connected=$observed_health_connected heartbeat_age=${observed_age}s"
}

log_recovery_started() {
    log_msg recovery_started
}

report_recovery_result() {
    final_service_enabled=false
    if service_enabled; then
        final_service_enabled=true
    fi
    write_status_if_needed "$recovery_action" "$final_service_enabled" "$observed_connected" "$observed_age"
    log_state "$recovery_action|$STATUS_REASON|$recover_count|$STATUS_ATTEMPT_ID"
}
