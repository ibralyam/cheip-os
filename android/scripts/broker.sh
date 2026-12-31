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
STATE=${ROOT%/rootfs}
LOG=$STATE/broker.log
ICONS=$H/.local/share/waydroid/data/icons

g() { chroot "$ROOT" /bin/setpriv --reuid=7777 --regid=7777 --clear-groups /usr/bin/env PATH=/usr/sbin:/usr/bin:/sbin:/bin "$@"; }
in_root() { chroot "$ROOT" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin "$@"; }

# Android package names only
pkg_ok() { case "$1" in ''|-*|*[!A-Za-z0-9._]*) return 1 ;; esac; }
third_party() { pm list packages --user $U -3 2>/dev/null | grep -qx "package:$1"; }

log() {
	echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
	# where the user can find it and send it
	cp "$LOG" /sdcard/Download/cheipos.log 2>/dev/null
}
tell() {
	a=$1
	shift
	am broadcast -a "org.cheipos.android.$a" -p org.cheipos.android "$@" >/dev/null 2>&1
}

# The cage: an Android profile of its own. Its apps have their own data,
# apart from the phone's. Falls back to the main user (0) if the phone refuses.
cage() {
	u=$(pm list users 2>/dev/null | sed -n 's/.*UserInfo{\([0-9]*\):CheipOS:.*/\1/p' | head -n 1)
	if [ -z "$u" ]; then
		o=$(pm create-user --profileOf 0 --managed CheipOS 2>&1)
		u=$(echo "$o" | sed -n 's/^Success: created user id \([0-9]*\).*/\1/p')
		[ -z "$u" ] && log "no separate profile: $o"
	fi
	if [ -n "$u" ]; then
		am start-user -w "$u" >/dev/null 2>&1
		settings put --user "$u" secure user_setup_complete 1 >/dev/null 2>&1
	fi
	echo "${u:-0}"
}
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
	# the shell asks again every 12 s while it waits for its own window:
	# open the app once
	now=$(date +%s)
	last=$(cat "$ROOT$Q/last-$1" 2>/dev/null || echo 0)
	echo "$now" > "$ROOT$Q/last-$1"
	[ $((now - last)) -lt 16 ] && return 0
	pm path --user $U "$1" >/dev/null 2>&1 || return 1
	# the app draws it inside its own window
	tell OPEN --es pkg "$1"
}

install_apk() {
	# through a real file: the package manager reads it like an adb install
	f=/data/local/tmp/cheipos-$$-$(date +%s).apk
	g cat "$1" > "$f" 2>/dev/null || { log "install: cannot read $1"; rm -f "$f"; return 1; }
	chmod 644 "$f"
	o=$(pm install -r -d --user $U "$f" 2>&1)
	rm -f "$f"
	log "install $1: $o"
	case "$o" in *Success*) tell SYNC ;; *) return 1 ;; esac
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
					cat $P.log >&2
					apk update >>$P.log 2>&1
					sleep 5
				done
				exit 1' sh "$2" $X 2>"$STATE/apk.err"
			r=$?
			[ $r = 0 ] || log "apk add $2: $(tail -n 15 "$STATE/apk.err")"
			return $r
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
		pkgs) pm list packages --user $U --show-versioncode -3 2>/dev/null ;;
		has) pkg_ok "$2" && pm path --user $U "$2" >/dev/null 2>&1 ;;
		uninstall) pkg_ok "$2" && third_party "$2" && ! protected "$2" && pm uninstall --user $U "$2" 2>&1 | grep -q Success && tell SYNC ;;
		share) pkg_ok "$2" && [ -n "$3" ] && am start --user $U -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "$3" -p "$2" >/dev/null 2>&1 ;;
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

log "broker starting"
U=$(cage)
echo "$U" > "$APP/cage"
chmod 644 "$APP/cage"
log "cage: Android user $U"
sync_apps
tell SYNC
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
