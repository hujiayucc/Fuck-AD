# Simulate the service's last recorded state without reading Android settings.
HEALTH_FILE=health.json
: > "$HEALTH_FILE"

read_accessibility_enabled() { echo "$accessibility_enabled"; }
package_stopped() { [ "$package_stopped_before_check" = true ]; }
json_bool() { [ "$health_connected" = true ]; }
last_heartbeat() { echo "$heartbeat_at"; }
last_connected_at() { echo "$last_connected_at"; }
now_sec() { echo 1000000000; }

accessibility_enabled=$1
package_stopped_before_check=$2
health_connected=$3
heartbeat_at=$4
last_connected_at=$5
package_stop_restore_candidate
