#!/system/bin/sh
MOD=/data/adb/modules/ocpmirror
setsid sh $MOD/bin/watch.sh >/dev/null 2>&1 &
