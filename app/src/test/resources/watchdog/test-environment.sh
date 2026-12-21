# Run in the temporary directory supplied by AutoSkipWatchdogTest.
APP_DATA_DIR=.
CONFIG_FILE=config.json
HEALTH_FILE=health.json
STATUS_FILE=status.json
RECOVERY_FILE=recovery.json
LOG_FILE=watchdog.log
PID_FILE=watchdog.pid
LOCK_DIR=watchdog.lock
SETTINGS_LOCK_DIR=settings.lock
SETTINGS_LOCK_OWNER_FILE="$SETTINGS_LOCK_DIR/owner"
SETTINGS_LOCK_OPERATION_FILE="$SETTINGS_LOCK_DIR/operation"
SETTINGS_LOCK_TOKEN_FILE="$SETTINGS_LOCK_DIR/token"
SETTINGS_LOCK_LEASE_FILE="$SETTINGS_LOCK_DIR/leaseUntilSeconds"
SETTINGS_LOCK_STARTED_FILE="$SETTINGS_LOCK_DIR/startedAtMillis"

# Individual fixtures replace only the commands needed for their assertions.
am() { exit 93; }
settings() { exit 93; }
dumpsys() { exit 93; }
cmd() { exit 93; }
kill() { exit 93; }
su() { exit 93; }

GRANT_FILE=grant.json
PENDING_FILE=pending
WATCHDOG_BOOT=7
package_stop_state() { echo false; }
system_query() { "$@"; }
