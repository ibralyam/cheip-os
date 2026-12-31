#!/bin/sh
# Inside the chroot, as the cheip user: the sound server, then the shell.
# stdout belongs to the shell's protocol.
pulseaudio -n --daemonize=yes --exit-idle-time=-1 --use-pid-file=no \
	--load="module-pipe-sink file=/run/cheip-audio/pcm format=s16le rate=48000 channels=2" \
	--load="module-suspend-on-idle" \
	--load="module-native-protocol-unix" >/dev/null 2>&1 || echo "no sound server" >&2
exec /usr/bin/cheip-android
