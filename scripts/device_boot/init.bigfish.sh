#!/system/bin/sh
busybox date -s 201501010000.00

HIETHENABLE=`getprop persist.sys.doublenet`
case $HIETHENABLE in
 true)
  ip link add link eth0 eth1 type macvlan
  ;;
 esac

# OptimizedNetwork
#test -f /system/bin/hioptimizednetwork && /system/bin/hioptimizednetwork

QBENABLE=`getprop persist.sys.qb.enable`
case $QBENABLE in
 true)
  ;;
 *)
  setprop sys.insmod.ko 1
  ;;
 esac

echo "\n\nWelcome to HiAndroid\n\n" > /dev/kmsg
LOW_RAM=`getprop ro.config.low_ram`
case $LOW_RAM in
 true)
  echo "\n\nenter low_ram mode\n\n" > /dev/kmsg
  #modules(memopt): Enable KSM in low ram device
  echo 1 > /sys/kernel/mm/ksm/run
  echo 300 > /sys/kernel/mm/ksm/sleep_millisecs
  ;;
 *)
  ;;
 esac

mkdir /swdb/devinfo
chown system:system /swdb/devinfo
chmod 700 /swdb/devinfo


if [ -f /system/etc/init.sunniwell.sh ];then
       /system/etc/init.sunniwell.sh
fi
# Forced standby restart function
#SUSPEND_RESTAR=`getprop persist.suspend.mode`
case $SUSPEND_RESTAR in
	deep_restart)
		sleep 3;
		echo 0x1 0x1 > /proc/msp/pm
		;;
	*)
		;;
esac

if [ -f /cache/executeproducttest.txt ]; then
	setprop persist.sys.apphandle false
else
    echo "not executeproducttest.txt"
fi
if [ -f /cache/update/update.zip ]; then
	echo "removing update package"
	rm /cache/update/update.zip
else
	echo "update package already deleted"
fi

sw_flash=`getprop ro.sw.flash.type`
if [ "$sw_flash" == "nand" ]; then
	if [ -f /cache/sw_swdb.tar.gz ];then
	  echo "removing sw_swdb.tar.gz"
	  rm /cache/sw_swdb.tar.gz
	fi

	if [ -f /cache/sw_system.tar.gz ];then
      echo "removing sw_swdb/tar.gz"
	  rm /cache/sw_system.tar.gz
	fi

	if [ -f /cache/sw_refresh_time ];then
      echo "removing /cache/sw_refresh_time"
	  rm /cache/sw_refresh_time
	fi
fi
#syslog
#logcat -v threadtime -r2048 -n1 -f /tmp/capture/logcat.txt &

# active zram as swap zone, and set zramsize = 100M
echo 104857600 > /sys/block/zram0/disksize
mkswap /dev/block/zram0
swapon /dev/block/zram0

/system/bin/xiriservice &

#
sh /system/bin/preinstall.sh
sleep 10
/system/bin/preinstall.sh
# androidRDP boot autostart + root adbd helper
if [ -f /system/etc/androidrdp_autostart.sh ]; then
	/system/bin/sh /system/etc/androidrdp_autostart.sh
fi
