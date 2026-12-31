#!/system/bin/sh
# Root, on the Android side. $1 = chroot, $2 = the app's files folder.
# Does a fixed list of things for the shell, which is an ordinary user.
# Every path the shell can write to is only touched from inside the chroot
# as that user, so a planted symlink cannot reach Android's files.
ROOT=$1
APP=$2
Q=/run/cheip-broker
H=/home/cheip
APPS=$H/.local/share/applications
ICONS=$H/.local/share/waydroid/data/icons

g() { chroot "$ROOT" /bin/setpriv --reuid=7777 --regid=7777 --clear-groups /usr/bin/env PATH=/usr/sbin:/usr/bin:/sbin:/bin "$@"; }
in_root() { chroot "$ROOT" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin "$@"; }

# Android package names only
pkg_ok() { case "$1" in ''|-*|*[!A-Za-z0-9._]*) return 1 ;; esac; }
third_party() { pm list packages -3 2>/dev/null | grep -qx "package:$1"; }
# never removed from here: this app and the root managers
protected() {
	case "$1" in org.cheipos.android|me.weishu.kernelsu*|com.rifsxd.ksunext|com.topjohnwu.magisk|me.bmax.apatch) return 0 ;; esac
	return 1
}

# the launchers of the user's Android apps, from the list the app writes
sync_apps() {
	[ -f "$APP/apps.tsv" ] || return 0
	g mkdir -p "$APPS" "$ICONS"
	tab=$(printf '\t')
	keep=" "
	while IFS="$tab" read -r p label; do
		pkg_ok "$p" || continue
		keep="$keep$p "
		[ -f "$APP/icons/$p.png" ] && g tee "$ICONS/$p.png" < "$APP/icons/$p.png" >/dev/null
		printf '[Desktop Entry]\nType=Application\nName=%s\nIcon=%s\n' "$label" "$ICONS/$p.png" |
			g tee "$APPS/waydroid.$p.desktop" >/dev/null
	done < "$APP/apps.tsv"
	for f in $(g ls "$APPS" 2>/dev/null); do
		case "$f" in waydroid.*.desktop) p=${f#waydroid.}; p=${p%.desktop} ;; *) continue ;; esac
		case "$keep" in *" $p "*) ;; *) g rm -f "$APPS/$f" ;; esac
	done
}

launch() {
	# the shell asks again every 12 s while it waits for a window that will not
	# come (the app is on Android's own screen): open it once
	now=$(date +%s)
	last=$(cat "$ROOT$Q/last-$1" 2>/dev/null || echo 0)
	echo "$now" > "$ROOT$Q/last-$1"
	[ $((now - last)) -lt 16 ] && return 0
	c=$(cmd package resolve-activity --brief -c android.intent.category.LAUNCHER -a android.intent.action.MAIN "$1" 2>/dev/null | tail -n 1)
	case "$c" in */*) am start -n "$c" >/dev/null 2>&1 ;; *) return 1 ;; esac
}

install_apk() {
	size=$(g stat -L -c %s "$1") || return 1
	g cat "$1" | pm install -r -S "$size" 2>&1 | grep -q Success
}

linux() {
	case "$2" in
		amberol|foliate|tuba|dialect|gnome-text-editor|gnome-console|gnome-chess|loupe|gnome-weather|gnome-sudoku|gnome-mines|warp|flare|dino|komikku|solanum|gnome-sound-recorder) ;;
		*) return 2 ;;
	esac
	case "$1" in
		add)
			X=
			[ "$2" = dialect ] && X=libspelling
			in_root /bin/sh -c '
				P=/run/cheip-linux-$1
				for try in 1 2 3; do
					apk add --progress-fd 3 "$@" 3>$P.progress >>$P.log 2>&1 && exit 0
					apk update >>$P.log 2>&1
					sleep 5
				done
				exit 1' sh "$2" $X
			;;
		del) in_root apk del "$2" >/dev/null 2>&1 ;;
		*) return 2 ;;
	esac
}

# Android is the phone itself: nothing here may stop, freeze or disable
# its apps, whatever the shell does for its own Waydroid
android() {
	case "$1" in
		start|stop|setup|booted|unfreeze|freeze|slim|ime|du|force-stop) return 0 ;;
		pkgs) pm list packages --show-versioncode -3 2>/dev/null ;;
		has) pkg_ok "$2" && pm path "$2" >/dev/null 2>&1 ;;
		uninstall) pkg_ok "$2" && third_party "$2" && ! protected "$2" && pm uninstall "$2" 2>&1 | grep -q Success ;;
		share) pkg_ok "$2" && [ -n "$3" ] && am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "$3" -p "$2" >/dev/null 2>&1 ;;
		*) return 1 ;;
	esac
}

run() {
	case "$1" in
		android) shift; android "$@" ;;
		linux) linux "$2" "$3" ;;
		waydroid)
			case "$2 $3" in
				"app install") install_apk "$4" ;;
				"app launch") pkg_ok "$4" && launch "$4" ;;
				"app remove") android uninstall "$4" ;;
				*) return 1 ;;
			esac ;;
		*) return 1 ;;
	esac
}

handle() {
	d=$Q/in/$1
	n=$(g cat "$d/n") || return
	case "$n" in [1-9]) ;; *) return ;; esac
	i=1
	a1= a2= a3= a4=
	while [ $i -le "$n" ] && [ $i -le 4 ]; do
		v=$(g cat "$d/$i")
		eval "a$i=\$v"
		i=$((i + 1))
	done
	# root-only folder: the output is collected where the shell cannot interfere
	out=$ROOT$Q/out-$1
	run "$a1" "$a2" "$a3" "$a4" > "$out"
	rc=$?
	g tee "$d/out" < "$out" >/dev/null
	rm -f "$out"
	g sh -c 'echo "$1" 1<>"$2"' sh "$rc" "$d/done"
}

sync_apps
seen=
( while kill -0 $$ 2>/dev/null; do
	s=$(cat "$APP/apps.stamp" 2>/dev/null)
	[ "$s" != "$seen" ] && { sync_apps; seen=$s; }
	sleep 4
done ) &
exec 9<>"$ROOT$Q/fifo"
while read -r id <&9; do
	case "$id" in r.*[!A-Za-z0-9]*) ;; r.??????) handle "$id" & ;; esac
done
