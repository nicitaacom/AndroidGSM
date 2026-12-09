#!/system/bin/sh
# outreach-tool Dialer plan-09 task 74 - AndroidGSM is back within CHECK_EVERY_SEC of any stop, nobody at the phone.
# 08.12.2026 23:24:59 MIUI's powerkeeper "AutoLockOffClean in night" closed AndroidGSM (a foreground service, adj 200)
# and Android's own restart never came - the phone stayed off the VPS until a USB cable at 09.12.2026 08:30.
# - Magisk runs every script in /data/adb/service.d at each boot, in the background: no wait for MIUI to let
#   BOOT_COMPLETED through (it holds it until the screen turns on)
# - RootUtils.keepGatewayRunning starts it at every AndroidGSM start too - a phone set up before this script has it
#   running from the 1st start on, with no reboot
# - its own wake lock: with AndroidGSM closed nothing else keeps the phone awake, and `sleep` stands still while the
#   phone sleeps (06:10-07:55 the phone woke every 15-25 min only)

PACKAGE=com.nicitaacom.androidgsm
PID_FILE=/data/adb/androidgsm-keep-running.pid
CHECK_EVERY_SEC=30
WAKE_LOCK_NAME=androidgsm_keep_running
# a bit longer than 1 check - the lock never lapses between 2 checks, and ends by itself if this script stops
WAKE_LOCK_NS=45000000000

# 1 copy at a time - AndroidGSM starts this script at each of its starts
OLD_PID=$(cat "$PID_FILE" 2>/dev/null)
if [ -n "$OLD_PID" ] && [ "$OLD_PID" != "$$" ] && grep -q androidgsm-keep-running "/proc/$OLD_PID/cmdline" 2>/dev/null; then
    exit 0
fi
echo $$ > "$PID_FILE"

while true; do
    echo "$WAKE_LOCK_NAME $WAKE_LOCK_NS" > /sys/power/wake_lock
    sleep $CHECK_EVERY_SEC
    [ "$(getprop sys.boot_completed)" = "1" ] || continue
    # AndroidGSM removed from the phone (Android deletes its data folder) - nothing left to start
    [ -d /data/data/$PACKAGE ] || exit 0
    pidof $PACKAGE > /dev/null && continue
    log -t AndroidGSMKeepRunning "AndroidGSM not running - starting GsmService"
    am start-foreground-service --user 0 -a $PACKAGE.action.START_SERVICE -n $PACKAGE/.GsmService > /dev/null 2>&1
done
