read_enabled_services() {
    enabled=$(settings --user 0 get secure enabled_accessibility_services 2>/dev/null) || return 1
    [ "$enabled" = "null" ] && enabled=""
    printf '%s\n' "$enabled"
}

read_accessibility_enabled() {
    enabled=$(settings --user 0 get secure accessibility_enabled 2>/dev/null) || return 1
    if [ "$enabled" = "null" ] || [ -z "$enabled" ]; then
        enabled=0
    fi
    printf '%s\n' "$enabled"
}

normalize_service_list() {
    value="$1"
    [ "$value" = "null" ] && value=""
    printf '%s' "$value" | tr -d '\r'
}

services_equal() {
    left=$(normalize_service_list "$1")
    right=$(normalize_service_list "$2")
    [ "$left" = "$right" ]
}

settings_put_services() {
    expected="$1"
    settings --user 0 put secure enabled_accessibility_services "$expected" || return 1
    actual=$(read_enabled_services) || return 1
    services_equal "$actual" "$expected"
}

settings_put_accessibility_enabled() {
    expected="$1"
    settings --user 0 put secure accessibility_enabled "$expected" || return 1
    actual=$(read_accessibility_enabled) || return 1
    [ "$actual" = "$expected" ]
}

service_list_contains() {
    service_list="$1"
    old_ifs="$IFS"
    IFS=":"
    for service_item in $service_list; do
        if [ "$service_item" = "$SERVICE_COMPONENT" ] ||
            [ "$service_item" = "$SERVICE_COMPONENT_SHORT" ]; then
            IFS="$old_ifs"
            return 0
        fi
    done
    IFS="$old_ifs"
    return 1
}

service_enabled() {
    enabled=$(read_enabled_services) || return 1
    service_list_contains "$enabled" || return 1
    [ "$(read_accessibility_enabled)" = "1" ]
}

merge_service() {
    if [ "$#" -gt 0 ]; then
        enabled="$1"
    else
        enabled=$(read_enabled_services) || return 1
    fi
    if service_list_contains "$enabled"; then
        echo "$enabled"
    elif [ -z "$enabled" ]; then
        echo "$SERVICE_COMPONENT_SHORT"
    else
        echo "$enabled:$SERVICE_COMPONENT_SHORT"
    fi
}

remove_service() {
    if [ "$#" -gt 0 ]; then
        enabled="$1"
    else
        enabled=$(read_enabled_services) || return 1
    fi
    result=""
    old_ifs="$IFS"
    IFS=":"
    for item in $enabled; do
        if [ -n "$item" ] &&
            [ "$item" != "$SERVICE_COMPONENT" ] &&
            [ "$item" != "$SERVICE_COMPONENT_SHORT" ]; then
            if [ -n "$result" ]; then
                result="$result:$item"
            else
                result="$item"
            fi
        fi
    done
    IFS="$old_ifs"
    echo "$result"
}
