#!/system/bin/sh
# androidRDP auto-start helper (CMDC EC6110 / Hi3798MV300)
# Launched as root at boot from /system/etc/init.bigfish.sh (bigfish-setup service).
# 1) keep root TCP adbd available for debugging
# 2) wait for Android boot complete, then start androidRDP automatically
LOG=/data/local/androidrdp_autostart.log
echo "--- androidRDP autostart begin ---" >> $LOG
/system/bin/date >> $LOG 2>&1

# Keep root ADB over TCP available on every boot.
/system/bin/setprop persist.sys.sw.adb_root 1
/system/bin/setprop service.adb.tcp.port 5555
/system/bin/setprop ctl.start adbd

# Wait for boot completed (max 120s)
i=0
while [ "$(/system/bin/getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 120 ]; do
    /system/bin/sleep 1
    i=$((i + 1))
done
# Give launcher/system UI a few seconds to settle
/system/bin/sleep 5

/system/bin/am start -n com.literdp.client/.SplashActivity >> $LOG 2>&1
echo "am_start_exit=$? boot=$(/system/bin/getprop sys.boot_completed) waited=$i adbd=$(/system/bin/getprop init.svc.adbd)" >> $LOG
