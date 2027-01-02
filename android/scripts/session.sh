#!/bin/sh
# Inside the chroot, as the cheip user: the sound server, then the shell.
# stdout belongs to the shell's protocol.
# stdout carries the frames: D-Bus and what it starts (the browser's helpers)
# wrote into it and stopped the screen. Only the shell gets it, on fd 3
if [ "$1" != bus ]; then
	exec 3>&1 1>&2
	exec dbus-run-session -- "$0" bus
fi
pulseaudio -n --daemonize=yes --exit-idle-time=-1 --use-pid-file=no \
	--load="module-pipe-sink file=/run/cheip-audio/pcm format=s16le rate=48000 channels=2" \
	--load="module-suspend-on-idle" \
	--load="module-native-protocol-unix" \
	--load="module-pipe-source file=/run/cheip-audio/mic source_name=phone format=s16le rate=48000 channels=1" \
	>/dev/null 2>&1 || echo "no sound server" >&2
pactl set-default-source phone >/dev/null 2>&1
# the app opens the phone's microphone only while something here records
(
	was=0
	pactl subscribe 2>/dev/null | while read -r line; do
		case "$line" in *source-output*) ;; *) continue ;; esac
		now=0
		[ -n "$(pactl list short source-outputs 2>/dev/null)" ] && now=1
		[ $now = $was ] || echo "cheip-event mic $now" >&2
		was=$now
	done
) &
echo "session: D-Bus and PulseAudio up, starting the shell"
# for the bug report (broker.sh)
mkdir -p "$HOME/.cache"
{ pactl list short sinks 2>&1; } > "$HOME/.cache/cheip-sound.log"
# a browser in a chroot: WebKit cannot build its own sandbox here
export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1 WEBKIT_DISABLE_DMABUF_RENDERER=1
# a new display size restarts the shell: same pipes, same screen
while :; do
	rm -f "$XDG_RUNTIME_DIR/gpu-ui-planned"
	/usr/bin/cheip-android 1>&3 3>&-
	rc=$?
	[ -f "$XDG_RUNTIME_DIR/gpu-ui-planned" ] || exit $rc
done
