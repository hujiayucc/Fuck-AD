package_is_stopped=true
start_calls=0
stop_calls=0
package_stopped() { [ "$package_is_stopped" = true ]; }
sleep() { :; }

am() {
    case "$1" in
        startservice)
            start_calls=$((start_calls + 1))
            [ "$can_start_service" = true ] || return 1
            package_is_stopped=false
            ;;
        stopservice)
            stop_calls=$((stop_calls + 1))
            ;;
        *)
            return 1
            ;;
    esac
}

can_start_service=$1
clear_package_stopped_state || exit "$?"
[ "$start_calls" -eq 1 ] && [ "$stop_calls" -eq 1 ]
