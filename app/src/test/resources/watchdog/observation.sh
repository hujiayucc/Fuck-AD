HEALTH_FILE=health.json
DUMP_CALLS=accessibility-calls
printf '%s\n' '{"serviceConnected":true,"lastConnectedAt":1699999990000,"lastHeartbeatAt":1699999999000}' > "$HEALTH_FILE"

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
