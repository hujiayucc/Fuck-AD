HEALTH_FILE=health.json
DUMP_CALLS=accessibility-calls
printf '%s\n' '{"boot":7,"serviceConnected":true,"lastConnectedAt":1699999990000,"lastHeartbeatAt":1699999999000}' > "$HEALTH_FILE"

now_sec() { echo 1700000000; }
service_pid() { echo 123; }
service_connection_records_all() {
    if [ "$sample" = dead ]; then
        printf 'ConnectionRecord{ target %s DEAD }\n' "$SERVICE_COMPONENT_SHORT"
    fi
}

dumpsys() {
    [ "$*" = accessibility ] || return 96
    echo accessibility >> "$DUMP_CALLS"
    case "$sample" in
        compact)
            printf 'Bound services: [] Binding services: [] Crashed services: %s\n' "$SERVICE_COMPONENT_SHORT"
            ;;
        multiline)
            printf 'Bound services:\n  %s\nBinding services:\nCrashed services:\n' "$SERVICE_COMPONENT"
            ;;
        binding)
            printf 'Bound services: Service[label=Another, flags=0]\n'
            printf 'Binding services: %s\n' "$SERVICE_COMPONENT_SHORT"
            ;;
        crashed)
            printf 'Bound services: Service[label=Fuck AD, flags=0]\n'
            printf 'Binding services:\nCrashed services: %s\n' "$SERVICE_COMPONENT"
            ;;
        *)
            printf 'Bound services: Service[label=Fuck AD, flags=0]\n'
            ;;
    esac
    printf 'Enabled services: %s\n' "$SERVICE_COMPONENT_SHORT"
}

for sample in fallback binding crashed dead compact multiline; do
    : > "$DUMP_CALLS"
    observe_service
    printf '%s %s %s %s %s %s\n' "$sample" "$observed_bound" "$observed_binding" \
        "$observed_crashed" "$observed_connected" "$(wc -l < "$DUMP_CALLS" | tr -d '[:space:]')"
done

# A wall clock jump cannot make a stale monotonic heartbeat healthy.
elapsed_seconds() { echo 1000; }
for beat in 999000 910000 1002000; do
    printf '{"boot":7,"serviceConnected":true,"lastConnectedAt":1699999990000,"lastHeartbeatAt":1699999999000,"heartbeatElapsed":%s}\n' "$beat" > "$HEALTH_FILE"
    observe_service || exit 93
    if [ "$beat" = 999000 ]; then
        observed_service_healthy || exit 94
    elif observed_service_healthy; then
        exit 95
    fi
done

elapsed_seconds() { echo 3000000; }
printf '%s\n' '{"boot":7,"serviceConnected":true,"lastConnectedAt":1699999990000,"lastHeartbeatAt":1699999999000,"heartbeatElapsed":2999999123}' > "$HEALTH_FILE"
observe_service && observed_service_healthy && [ "$observed_age" = 1 ] || exit 97
