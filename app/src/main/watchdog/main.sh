# 一轮只执行一个动作。轮询等待统一由 loop_watchdog 负责。
watchdog_tick() {
    reset_check_status
    plan_check
    case "$check_action" in
        recover) attempt_recovery ;;
        *) report_check "$check_action" ;;
    esac
}

watchdog_exit() {
    trap '' TERM INT HUP
    if [ "$pending_rebind" = true ]; then restore_rebind_state; fi
    settings_lock_release
    cleanup_pid
}

loop_watchdog() {
    trap watchdog_exit EXIT
    trap 'if [ "$transaction_active" = true ]; then exit_requested=true; else exit 0; fi' TERM INT HUP
    echo $$ > "$PID_FILE.tmp.$$"
    mv "$PID_FILE.tmp.$$" "$PID_FILE"
    wait_until_system_ready
    mkdir -p "$APP_DATA_DIR"

    last_status_signature=""
    last_status_write_sec=0
    last_log_signature=""
    WATCHDOG_BOOT=$(read_boot_count)
    is_decimal "$WATCHDOG_BOOT" || WATCHDOG_BOOT=-1
    ready_at=$(now_sec)
    load_recovery_state
    write_status "starting" false false -1 "$recover_count" "$last_recover_at"
    last_status_write_sec=$(elapsed_seconds) || last_status_write_sec=0
    log_state "starting" "watchdog ready for Android user 0"

    while true; do
        watchdog_tick
        sleep "$next_check_seconds" &
        wait "$!"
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
            stop_watchdog && start_watchdog
            ;;
        *) start_watchdog ;;
    esac
}

watchdog_main "$@"
