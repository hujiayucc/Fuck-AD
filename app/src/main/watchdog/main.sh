# 一轮只执行一个动作。轮询等待统一由 loop_watchdog 负责。
watchdog_tick() {
    reset_check_status
    plan_check
    case "$check_action" in
        recover) attempt_recovery ;;
        *) report_check "$check_action" ;;
    esac
}

loop_watchdog() {
    trap 'settings_lock_release; cleanup_pid' EXIT
    trap 'exit 0' TERM INT HUP
    echo $$ > "$PID_FILE.tmp.$$"
    mv "$PID_FILE.tmp.$$" "$PID_FILE"
    wait_until_system_ready
    mkdir -p "$APP_DATA_DIR"

    last_status_signature=""
    last_status_write_sec=0
    last_log_signature=""
    ready_at=$(now_sec)
    load_recovery_state
    write_status "starting" false false -1 "$recover_count" "$last_recover_at"
    last_status_write_sec="$ready_at"
    log_state "starting" "watchdog ready for Android user 0"

    while true; do
        watchdog_tick
        sleep "$next_check_seconds"
    done
}

watchdog_main() {
    case "$1" in
        __daemon_child)
            loop_watchdog
            ;;
        stop)
            stop_watchdog
            ;;
        restart)
            stop_watchdog
            start_watchdog
            ;;
        *) start_watchdog ;;
    esac
}

watchdog_main "$@"
