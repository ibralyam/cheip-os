#!/system/bin/sh
# Root. $1 = the app's files folder (rootfs.bin = rootfs tar.gz, version).
# Removals use fixed paths only.
set -e
SRC=${1:?}
BASE=/data/local/cheipos
[ "$(id -u)" = 0 ] || { echo "not root"; exit 1; }
want=$(cat "$SRC/version")
[ "$(cat $BASE/version 2>/dev/null)" = "$want" ] && [ -x $BASE/rootfs/usr/bin/cheip-android ] && exit 0
# never delete while something is mounted below (it could be /sys or /dev)
if grep -q " $BASE/" /proc/mounts; then echo "something is still mounted in $BASE, reboot first"; exit 1; fi
mkdir -p $BASE
chmod 700 $BASE
rm -rf /data/local/cheipos/rootfs.new
mkdir $BASE/rootfs.new
tar -xzf "$SRC/rootfs.bin" -C $BASE/rootfs.new
[ -x $BASE/rootfs.new/usr/bin/cheip-android ] || { echo "bad rootfs"; exit 1; }
# the user's data survives an update
if [ -d $BASE/rootfs/home ]; then
	rmdir $BASE/rootfs.new/home/cheip $BASE/rootfs.new/home
	mv $BASE/rootfs/home $BASE/rootfs.new/home
fi
rm -rf /data/local/cheipos/rootfs
mv $BASE/rootfs.new $BASE/rootfs
echo "$want" > $BASE/version
