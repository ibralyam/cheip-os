#!/system/bin/sh
# Root. $1 = enter | leave. Bluetooth and Location are put back on leaving as
# they were before cheipOS, and set again as cheipOS had them on return.
D=/data/local/cheipos
[ -d $D ] || exit 0
bt() { [ "$(settings get global bluetooth_on)" = 0 ] && echo off || echo on; }
loc() { [ "$(settings get secure location_mode)" = 0 ] && echo off || echo on; }
set_bt() { [ "$(bt)" = "$1" ] && return; if [ "$1" = on ]; then svc bluetooth enable; else svc bluetooth disable; fi; }
set_loc() { [ "$(loc)" = "$1" ] && return; if [ "$1" = on ]; then v=true; else v=false; fi; cmd location set-location-enabled $v; }
nav_free() {
	[ -f $D/nav.outside ] || return 0
	cmd statusbar send-disable-flag none >/dev/null 2>&1
	read -r l r < $D/nav.outside
	for s in left:$l right:$r; do
		k=back_gesture_inset_scale_${s%:*}
		case "${s#*:}" in null) settings delete secure $k >/dev/null ;; *) settings put secure $k "${s#*:}" ;; esac
	done
	rm -f $D/nav.outside
}
case "$1" in
	block)
		[ -f $D/nav.outside ] || echo "$(settings get secure back_gesture_inset_scale_left) $(settings get secure back_gesture_inset_scale_right)" > $D/nav.outside
		settings put secure back_gesture_inset_scale_left 0
		settings put secure back_gesture_inset_scale_right 0
		cmd statusbar send-disable-flag home recents >/dev/null 2>&1
		;;
	free) nav_free ;;
	enter)
		# twice in a row must not overwrite what the phone was like
		[ -f $D/radios.outside ] && exit 0
		echo "$(bt) $(loc)" > $D/radios.outside
		settings get global power_button_long_press > $D/power.outside
		settings put global power_button_long_press 0
		if read -r b l < $D/radios.inside 2>/dev/null; then set_bt "$b"; set_loc "$l"; fi
		;;
	leave)
		nav_free
		[ -f $D/radios.outside ] || exit 0
		echo "$(bt) $(loc)" > $D/radios.inside
		read -r b l < $D/radios.outside
		set_bt "$b"
		set_loc "$l"
		p=$(cat $D/power.outside 2>/dev/null)
		case "$p" in ''|null) settings delete global power_button_long_press >/dev/null ;; *) settings put global power_button_long_press "$p" ;; esac
		rm -f $D/radios.outside $D/power.outside
		;;
esac
