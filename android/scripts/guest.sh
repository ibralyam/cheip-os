#!/bin/sh
# Inside the chroot, as the cheip user. Stands in for `doas` and `waydroid`:
# the request goes to broker.sh (root, on the Android side), which only does
# what it has on its list.
Q=/run/cheip-broker
[ -p "$Q/fifo" ] || exit 1
name=${0##*/}
# the shell looks for a running "waydroid session start": stay alive
if [ "$name" = waydroid ] && [ "$1 $2" = "session start" ]; then
	while :; do sleep 3600; done
fi
if [ "$name" = doas ]; then
	[ "$1" = -n ] && shift
	[ "$1" = /usr/libexec/cheip/cheip-helper ] || exit 1
	shift
	# the Wi-Fi password arrives on stdin: name, id, bytes, password
	if [ "$1" = wifi-connect ]; then
		IFS= read -r ssid
		read -r _
		read -r _
		IFS= read -r psk
		set -- wifi-connect "$ssid" "$psk"
	fi
elif [ "$name" = bluetoothctl ]; then
	set -- btctl "$@"
else
	set -- "$name" "$@"
fi
d=$(mktemp -d "$Q/in/r.XXXXXX") || exit 1
n=0
for a in "$@"; do
	n=$((n + 1))
	printf '%s' "$a" > "$d/$n"
done
echo "$n" > "$d/n"
mkfifo "$d/done"
exec 8<>"$d/done"
echo "${d##*/}" > "$Q/fifo"
read -r rc <&8
[ -f "$d/out" ] && cat "$d/out"
[ -f "$d/err" ] && cat "$d/err" >&2
rm -rf "$d"
exit "${rc:-1}"
