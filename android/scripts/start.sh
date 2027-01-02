#!/system/bin/sh
# Root. $1 = width, $2 = height. stdin/stdout belong to the shell's protocol.
# broker.sh and guest.sh sit next to this script.
# Everything is mounted in a private mount namespace: it goes away with the
# processes, and nothing shows up in Android.
ROOT=/data/local/cheipos/rootfs
UIDN=7777
APP=${0%/*}
if [ "$1" != inside ]; then
	exec unshare -m /system/bin/sh "$0" inside "$1" "$2"
fi
W=$2 H=$3
exec 3>&1 1>&2
# never stop without a word: the app shows these lines
trap 'echo "start.sh ended with code $?"' EXIT
set -e
say() { echo "cheipos: $*"; }
say "kernel $(uname -r) on $(getprop ro.product.model), Android $(getprop ro.build.version.release)"
# refuse to mount anything unless mounts stay private to us
mount --make-rprivate / 2>/dev/null || mount -o rprivate none / || { echo "cannot make mounts private"; exit 1; }

# leftovers of an earlier run
for p in /proc/[0-9]*; do
	if grep -q "^Uid:[[:space:]]*$UIDN[[:space:]]" $p/status 2>/dev/null; then kill -9 ${p#/proc/} 2>/dev/null || true; fi
done

say "mount proc, sys, dev in a private namespace"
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
# the phone's own folders, so that Files, Photos and Storage show them
# (after chown, which must never reach them)
for m in Pictures:Pictures DCIM:DCIM Movies:Movies Music:Music Documents:Documents Downloads:Download; do
	s=/data/media/0/${m#*:}
	d=$ROOT/home/cheip/${m%:*}
	[ -d $s ] || continue
	mkdir -p $d
	mount -o bind $s $d || echo "cannot show ${m#*:}"
done
# the SD card, if there is one in at start
for s in /mnt/media_rw/*-*; do
	[ -d "$s" ] || continue
	mkdir -p $ROOT/home/cheip/SDCard
	mount -o bind "$s" $ROOT/home/cheip/SDCard || echo "cannot show the SD card"
	break
done

say "userland $(cat $ROOT/etc/alpine-release 2>/dev/null) (Alpine), shared folders mounted"
# videos an earlier version saved unreadable
chmod 664 /data/media/0/Movies/VID_*.mp4 2>/dev/null || true
dns=$(getprop net.dns1)
printf 'nameserver %s\n' "${dns:-1.1.1.1}" > $ROOT/etc/resolv.conf
tz=$(getprop persist.sys.timezone)

# Android and Linux apps: the shell asks for `doas` and `waydroid`, guest.sh
# passes that on to broker.sh
mkdir -p $ROOT/usr/local/bin $ROOT/var/lib/waydroid/images
cp "$APP/guest.sh" $ROOT/usr/local/bin/cheip-guest
chmod 755 $ROOT/usr/local/bin/cheip-guest
ln -sf cheip-guest $ROOT/usr/local/bin/waydroid
ln -sf cheip-guest $ROOT/usr/local/bin/doas
ln -sf cheip-guest $ROOT/usr/local/bin/nmcli
ln -sf cheip-guest $ROOT/usr/local/bin/mmcli
ln -sf cheip-guest $ROOT/usr/local/bin/bluetoothctl
# the shell looks for Waydroid here before it offers to install an APK
ln -sf ../local/bin/cheip-guest $ROOT/usr/bin/waydroid
# a stand-in torch LED (see broker.sh): the real /sys stays read by nobody else
if [ -d $ROOT/sys/class/leds ]; then
	mount -t tmpfs -o mode=755 tmpfs $ROOT/sys/class/leds
	mkdir $ROOT/sys/class/leds/torch
	echo 1 > $ROOT/sys/class/leds/torch/max_brightness
	echo 0 > $ROOT/sys/class/leds/torch/brightness
	chown $UIDN:$UIDN $ROOT/sys/class/leds/torch/brightness
fi
# what the shell checks before it offers Android apps
touch $ROOT/var/lib/waydroid/waydroid.cfg $ROOT/var/lib/waydroid/images/system.img
Q=$ROOT/run/cheip-broker
mkdir -m 755 $Q
mkdir -m 700 $Q/in
chown $UIDN:$UIDN $Q/in
mkfifo -m 600 $Q/fifo
chown $UIDN:$UIDN $Q/fifo
# sound: PulseAudio writes into a pipe that the app plays. A real folder, so
# that the app can open it from outside this mount namespace
mkdir -p /data/local/cheipos/audio $ROOT/run/cheip-audio
rm -f /data/local/cheipos/audio/pcm
mkfifo -m 600 /data/local/cheipos/audio/pcm
chown $UIDN:$UIDN /data/local/cheipos/audio /data/local/cheipos/audio/pcm
mount -o bind /data/local/cheipos/audio $ROOT/run/cheip-audio
cp "$APP/session.sh" $ROOT/usr/local/bin/cheip-session
chmod 755 $ROOT/usr/local/bin/cheip-session

# a broker left by a run that was killed
old=$(cat /data/local/cheipos/broker.pid 2>/dev/null || true)
if [ -n "$old" ] && grep -q broker.sh /proc/$old/cmdline 2>/dev/null; then kill $old 2>/dev/null || true; fi
/system/bin/sh "$APP/broker.sh" $ROOT "$APP" </dev/null >/dev/null 2>&1 3>&- &
broker=$!
echo $broker > /data/local/cheipos/broker.pid

# the boot log: what is really there
grep " $ROOT" /proc/mounts | while read -r src dst type _; do say "mounted $type ${dst#$ROOT}"; done
grep -E '^(MemTotal|MemAvailable|SwapTotal|SwapFree):' /proc/meminfo
echo "cpu: $(grep -c ^processor /proc/cpuinfo) cores, $(getprop ro.soc.model)"
dmesg 2>/dev/null | tail -n 40
chroot $ROOT /sbin/apk info -v 2>/dev/null | while read -r pkg; do echo "[ ok ] $pkg"; done
say "root broker pid $broker, starting cheip-session as uid $UIDN"
# 3003 = Android's "inet" group: without it no sockets
set +e
chroot $ROOT /usr/bin/env -i \
	PATH=/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/home/cheip USER=cheip LANG=C.UTF-8 \
	TZ="${tz:-UTC}" XDG_RUNTIME_DIR=/run/user/$UIDN \
	CHEIP_ANDROID_HOST=1 CHEIP_ANDROID_SIZE=${W}x${H} SLINT_SCALE_FACTOR=2 CHEIP_RENDERER=software \
	setpriv --reuid=$UIDN --regid=$UIDN --groups=3003,1023 --no-new-privs \
	/usr/local/bin/cheip-session 1>&3 3>&-
rc=$?
kill $broker 2>/dev/null
# the sound server outlives the shell
for p in /proc/[0-9]*; do
	if grep -q "^Uid:[[:space:]]*$UIDN[[:space:]]" $p/status 2>/dev/null; then kill -9 ${p#/proc/} 2>/dev/null || true; fi
done
exit $rc
# whatever ended cheipOS, Android gets its gestures back
sh "$APP/radios.sh" free
