#!/system/bin/sh
set -e
mkdir -p /data/adb/modules/zfart/zygisk
cp /data/local/tmp/zfart.so /data/adb/modules/zfart/zygisk/arm64-v8a.so
cp /data/local/tmp/zfart.prop /data/adb/modules/zfart/module.prop
chmod 644 /data/adb/modules/zfart/module.prop
chmod 755 /data/adb/modules/zfart/zygisk/arm64-v8a.so
touch /data/adb/modules/zfart/update
ls -lR /data/adb/modules/zfart
