#!/system/bin/sh
# 卸载 ocpmirror：停守护并清掉运行时状态目录
pkill -f 'ocpmirror' 2>/dev/null
rm -rf /data/local/ocp_mirror
exit 0
