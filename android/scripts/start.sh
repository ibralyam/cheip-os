#!/system/bin/sh
# Root. $1 = width, $2 = height. stdin/stdout belong to the shell's protocol.
# Everything is mounted in a private mount namespace: it goes away with the
# processes, and nothing shows up in Android.
ROOT=/data/local/cheipos/rootfs
UIDN=7777
if [ "$1" != inside ]; then
	exec unshare -m /system/bin/sh "$0" inside "$1" "$2"
fi
W=$2 H=$3
exec 3>&1 1>&2
set -e
# refuse to mount anything unless mounts stay private to us
mount --make-rprivate / 2>/dev/null || mount -o rprivate none / || { echo "cannot make mounts private"; exit 1; }

# leftovers of an earlier run
for p in /proc/[0-9]*; do
	if grep -q "^Uid:[[:space:]]*$UIDN[[:space:]]" $p/status 2>/dev/null; then kill -9 ${p#/proc/} 2>/dev/null || true; fi
done

mount -t proc proc $ROOT/proc
# no remount to read-only: it fails on Android (EBUSY). The shell runs as an
# ordinary uid, which cannot write to backlight, LEDs or power anyway.
mount -o bind /sys $ROOT/sys
# a small /dev of its own: no input, audio, GPU or block devices
mount -t tmpfs -o mode=755 tmpfs $ROOT/dev
for n in null:1:3 zero:1:5 full:1:7 random:1:8 urandom:1:9 tty:5:0; do
	name=${n%%:*}
	rest=${n#*:}
	mknod -m 666 $ROOT/dev/$name c ${rest%:*} ${rest#*:}
done
mkdir -p $ROOT/dev/pts $ROOT/dev/shm
mount -t devpts -o newinstance,ptmxmode=0666 devpts $ROOT/dev/pts
ln -s pts/ptmx $ROOT/dev/ptmx
ln -s /proc/self/fd $ROOT/dev/fd
mount -t tmpfs -o mode=1777 tmpfs $ROOT/dev/shm
mount -t tmpfs -o mode=1777 tmpfs $ROOT/tmp
mount -t tmpfs -o mode=755 tmpfs $ROOT/run
mkdir -p $ROOT/run/user/$UIDN $ROOT/home/cheip
chown $UIDN:$UIDN $ROOT/run/user/$UIDN
chmod 700 $ROOT/run/user/$UIDN
chown -R $UIDN:$UIDN $ROOT/home/cheip

dns=$(getprop net.dns1)
printf 'nameserver %s\n' "${dns:-1.1.1.1}" > $ROOT/etc/resolv.conf
tz=$(getprop persist.sys.timezone)

# 3003 = Android's "inet" group: without it no sockets
exec chroot $ROOT /usr/bin/env -i \
	PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/home/cheip USER=cheip LANG=C.UTF-8 \
	TZ="${tz:-UTC}" XDG_RUNTIME_DIR=/run/user/$UIDN \
	CHEIP_ANDROID_SIZE=${W}x${H} SLINT_SCALE_FACTOR=2 CHEIP_RENDERER=software \
	setpriv --reuid=$UIDN --regid=$UIDN --groups=3003 --no-new-privs \
	dbus-run-session -- /usr/bin/cheip-android 1>&3 3>&-
