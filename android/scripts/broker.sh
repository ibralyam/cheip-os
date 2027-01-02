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

g() { chroot "$ROOT" /bin/setpriv --reuid=7777 --regid=7777 --groups=1023 /usr/bin/env PATH=/usr/sbin:/usr/bin:/sbin:/bin "$@"; }
in_root() { chroot "$ROOT" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin "$@"; }

# Android package names only
pkg_ok() { case "$1" in ''|-*|*[!A-Za-z0-9._]*) return 1 ;; esac; }
log() {
	echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
	# where the user can find it and send it
	cp "$LOG" /sdcard/Download/cheipos.log 2>/dev/null
}
tell() {
	a=$1
	shift
	am broadcast -a "org.cheipos.android.$a" -p io.github.ibralyam.cheipos "$@" >/dev/null 2>&1
}

# The engine: an app without root that keeps the Android apps inside itself.
# They are not installed on the phone.
ENGINE=io.github.ibralyam.cheipos.apps
C=content://$ENGINE.control
engine() {
	v=$(md5sum "$APP/engine.apk" 2>/dev/null | cut -c1-32)
	[ "$v" = "$(cat "$STATE/engine.version" 2>/dev/null)" ] && pm path $ENGINE >/dev/null 2>&1 && return 0
	f=/data/local/tmp/cheipos-engine.apk
	cp "$APP/engine.apk" $f && chmod 644 $f || return 1
	X=
	[ "$(getprop ro.build.version.sdk)" -ge 34 ] 2>/dev/null && X=--bypass-low-target-sdk-block
	o=$(pm install -r $X $f 2>&1)
	rm -f $f
	log "engine: $o"
	case "$o" in *Success*) ;; *) return 1 ;; esac
	appops set $ENGINE MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
	appops set $ENGINE REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1
	echo "$v" > "$STATE/engine.version"
}
apps() { content read --uri $C/apps 2>/dev/null; }
ask() { content call --uri $C --method "$@" 2>&1; }

# the launchers of the apps inside the engine
sync_apps() {
	g mkdir -p "$APPS" "$ICONS"
	apps > "$STATE/apps.tsv"
	tab=$(printf '\t')
	keep=" "
	while IFS="$tab" read -r p code label; do
		pkg_ok "$p" || continue
		keep="$keep$p "
		content read --uri $C/icon/$p 2>/dev/null | g tee "$ICONS/$p.png" >/dev/null
		printf '[Desktop Entry]\nType=Application\nName=%s\nIcon=%s\n' "$label" "$ICONS/$p.png" |
			g tee "$APPS/waydroid.$p.desktop" >/dev/null
	done < "$STATE/apps.tsv"
	for f in $(g ls "$APPS" 2>/dev/null); do
		case "$f" in waydroid.*.desktop) p=${f#waydroid.}; p=${p%.desktop} ;; *) continue ;; esac
		case "$keep" in *" $p "*) ;; *) g rm -f "$APPS/$f" ;; esac
	done
}
has() { pkg_ok "$1" && apps | cut -f1 | grep -qxF "$1"; }

launch() {
	# the shell asks again every 12 s while it waits for its own window:
	# open the app once
	now=$(date +%s)
	last=$(cat "$ROOT$Q/last-$1" 2>/dev/null || echo 0)
	echo "$now" > "$ROOT$Q/last-$1"
	[ $((now - last)) -lt 16 ] && return 0
	has "$1" || return 1
	# the app draws it inside its own window
	tell OPEN --es pkg "$1"
	report "$1" &
}

# what Android says about an app that was just opened, for a blank screen
report() {
	sleep 12
	f=$STATE/apps.log
	{
		date
		echo "opened: $1"
		dumpsys activity activities | grep -E 'Display #|Hist |ResumedActivity' | head -n 40
		logcat -d -t 1500 | grep -E 'cheipos|blackbox|BlackBox|VirtualApp|ProxyActivity|ActivityStack|AndroidRuntime|FATAL|Fatal signal|SecurityException|ActivityTaskManager|DEBUG |CheipOS' | tail -n 250
	} > "$f" 2>&1
	cp "$f" /sdcard/Download/cheipos-apps.log 2>/dev/null
	# a force close often comes later: Android keeps those apart
	sleep 45
	{ echo "== crashes"; logcat -b crash -d -t 200; } >> "$f" 2>&1
	cp "$f" /sdcard/Download/cheipos-apps.log 2>/dev/null
}

install_apk() {
	g cat "$1" | content write --uri $C/apk || { log "install: cannot copy $1"; return 1; }
	o=$(ask install)
	log "install $1: $o"
	case "$o" in *result=done*) sync_apps ;; *) return 1 ;; esac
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

# Android itself is the phone: nothing here may stop, freeze or disable it,
# whatever the shell does for its own Waydroid
android() {
	case "$1" in
		start|stop|setup|booted|unfreeze|freeze|slim|ime|du|force-stop) return 0 ;;
		pkgs) apps | while IFS="$(printf '\t')" read -r p code label; do echo "package:$p versionCode:$code"; done ;;
		has) has "$2" ;;
		uninstall) has "$2" && ask uninstall --arg "$2" | grep -q result=done && sync_apps ;;
		*) return 1 ;;
	esac
}

# the phone's radios
onoff() { case "$2" in on) $1 enable ;; off) $1 disable ;; *) return 1 ;; esac; }
radio() {
	case "$1 $2" in
		"wifi ") cmd wifi status 2>/dev/null | grep -q "Wifi is enabled" && echo enabled || echo disabled ;;
		"wifi "*) onoff "svc wifi" "$2" ;;
		"wwan "*) onoff "svc data" "$2" ;;
		*) return 1 ;;
	esac
}
# the networks around, as `nmcli -t` prints them: in use, name, signal, security
wifi_list() {
	# the app asks Android itself; `cmd wifi` only if that gives nothing
	if [ "$1" = yes ]; then
		content read --uri content://io.github.ibralyam.cheipos.bt/wifi 2>/dev/null
	fi
	now=$(cmd wifi status 2>/dev/null | sed -n 's/.*Wifi is connected to "\(.*\)".*/\1/p' | head -n 1)
	[ "$1" = yes ] && cmd wifi start-scan >/dev/null 2>&1 && sleep 3
	cmd wifi list-scan-results 2>/dev/null | NOW="$now" awk '
		NR > 1 && $1 ~ /:/ {
			rssi = $3; sub(/\(.*/, "", rssi)
			name = $0
			sub(/^[ \t]*[^ \t]+[ \t]+[^ \t]+[ \t]+[^ \t]+[ \t]+[^ \t]+[ \t]+/, "", name)
			flags = ""
			if (match(name, /[ \t]*\[/)) { flags = substr(name, RSTART); name = substr(name, 1, RSTART - 1) }
			sub(/[ \t]+$/, "", name)
			if (name == "") next
			use = name == ENVIRON["NOW"] ? "*" : " "
			level = 2 * (rssi + 100); if (level > 100) level = 100; if (level < 0) level = 0
			sec = flags ~ /WPA|RSN|SAE|WEP/ ? "WPA2" : ""
			gsub(/\\/, "\\\\", name); gsub(/:/, "\\:", name)
			print use ":" name ":" level ":" sec
		}'
}
wifi_connect() {
	if [ -z "$2" ]; then o=$(cmd wifi connect-network "$1" open 2>&1)
	else o=$(cmd wifi connect-network "$1" wpa2 "$2" 2>&1); fi
	case "$o" in *rror*|*xception*|*ailed*) log "wifi: $o"; return 1 ;; esac
	# the command only starts it: wait for the phone to say connected
	for try in 1 2 3 4 5 6 7 8 9 10; do
		sleep 2
		cmd wifi status 2>/dev/null | grep -qF "connected to \"$1\"" && return 0
	done
	echo "Secrets were required" >&2
	return 1
}
nm() {
	case "$*" in
		"radio "*) radio "$2" "$3" ;;
		"-t -f IN-USE,SSID,SIGNAL,SECURITY dev wifi list"*) wifi_list yes ;;
		"-t -f IN-USE,SIGNAL device wifi list"*) wifi_list no | grep '^\*' | awk -F: '{print "*:" $(NF-1)}' ;;
		"dev wifi connect "*) wifi_connect "$4" "" ;;
		*) return 1 ;;
	esac
}

# Bluetooth devices: the app has Android's Bluetooth
bt_app() { content read --uri "content://io.github.ibralyam.cheipos.bt/$1" 2>/dev/null; }
btctl() {
	t=
	while :; do
		case "$1" in
			--agent) shift 2 ;;
			--timeout) t=$2; shift 2 ;;
			*) break ;;
		esac
	done
	case "$2" in *[!0-9A-Fa-f:]*) m= ;; *) m=$2 ;; esac
	case "$1" in
		devices) case "$2" in Paired) bt_app paired ;; Connected) bt_app connected ;; *) bt_app devices ;; esac ;;
		scan) bt_app "scan/${t:-8}" ;;
		pair|connect|remove|info) [ -n "$m" ] && bt_app "$1/$m" ;;
		pairable|trust|disconnect) return 0 ;;
		*) return 1 ;;
	esac
}

# the phone's modem, printed as `mmcli` prints it
M=/data/local/cheipos/modem
MM=/org/freedesktop/ModemManager1
app() { content read --uri "content://io.github.ibralyam.cheipos.bt/$1" 2>/dev/null; }
b64() { printf '%s' "$1" | base64 | tr -d '\n' | tr '+/' '-_'; }
sms_rows() { content query --uri content://sms/inbox --projection _id:address:date:body "$@" 2>/dev/null; }
call_state() { dumpsys telephony.registry 2>/dev/null | sed -n 's/.*mCallState=\([0-9]\).*/\1/p' | sort -r | head -n 1; }
sms_seen() {
	# only messages that arrive from now on: old ones stay Android's
	[ -f $M/seen ] || sms_rows --sort "_id DESC" | sed -n '1s/^Row: 0 _id=\([0-9]*\).*/\1/p' > $M/seen
	n=$(cat $M/seen); echo "${n:-0}"
}
mm() {
	mkdir -p $M
	case "$*" in
		"-m any --voice-list-calls")
			s=$(call_state)
			if [ "${s:-0}" = 0 ]; then rm -f $M/dir $M/number; return; fi
			echo "    $MM/Call/1" ;;
		*"--voice-create-call=number="*)
			n=${3#*number=}
			printf '%s' "$n" | tr -cd '0-9+*#' > $M/number
			echo out > $M/dir
			echo "Successfully created new call: $MM/Call/1" ;;
		"-o $MM/Call/1 --start") am start -a android.intent.action.CALL -d "tel:$(sed 's/#/%23/g' $M/number)" >/dev/null 2>&1 ;;
		"-o $MM/Call/1 --accept") input keyevent KEYCODE_CALL ;;
		"-o $MM/Call/1 --hangup") input keyevent KEYCODE_ENDCALL ;;
		"-o $MM/Call/1 -K")
			s=$(call_state)
			d=$(cat $M/dir 2>/dev/null)
			n=$(cat $M/number 2>/dev/null)
			case "${s:-0}" in
				1) d=incoming; st=ringing-in
					n=$(dumpsys telephony.registry 2>/dev/null | sed -n 's/.*mCallIncomingNumber=\([0-9+]\{1,\}\).*/\1/p' | head -n 1)
					echo in > $M/dir; printf '%s' "$n" > $M/number ;;
				2) st=active ;;
				*) st=terminated ;;
			esac
			[ "$d" = in ] && d=incoming
			[ "$d" = out ] && d=outgoing
			echo "call.properties.number : $n"
			echo "call.properties.direction : $d"
			echo "call.properties.state : $st" ;;
		"-m any --messaging-list-sms")
			last=$(sms_seen)
			sms_rows --where "_id>$last" | sed -n 's/^Row: [0-9]* _id=\([0-9]*\),.*/\1/p' | while read -r i; do echo "    $MM/SMS/$i"; done ;;
		"-s $MM/SMS/out --send")
			r=$(app "sms/$(b64 "$(cat $M/to)")/$(b64 "$(cat $M/text)")")
			[ "$r" = ok ] ;;
		"-s $MM/SMS/"*" -K")
			i=${2##*/}
			case "$i" in ''|*[!0-9]*) return 1 ;; esac
			row=$(sms_rows --where "_id=$i" | tr '\n' ' ')
			a=${row#*address=}; a=${a%%, date=*}
			d=${row#*date=}; d=${d%%, body=*}
			echo "sms.properties.state : received"
			echo "sms.content.number : $a"
			echo "sms.content.text : ${row#*body=}"
			echo "sms.properties.timestamp : $(date -d "@$((d / 1000))" +%Y-%m-%dT%H:%M:%S%:z 2>/dev/null)" ;;
		"-m any --messaging-create-sms="*)
			a=${3#*=text=\'}
			printf '%s' "${a%\',number=*}" > $M/text
			n=${a##*number=\'}
			printf '%s' "${n%\'}" > $M/to
			echo "Successfully created new SMS: $MM/SMS/out" ;;
		"-m any --messaging-delete-sms="*)
			# never deleted from Android: only not shown again
			i=${3##*/}
			case "$i" in ''|*[!0-9]*) return 0 ;; esac
			[ "$i" -gt "$(sms_seen)" ] && echo "$i" > $M/seen
			return 0 ;;
		"-m any --location-get -K") app gps ;;
		"-m any --location-enable-"*) cmd location set-location-enabled true ;;
		"-m any --location-disable-"*) return 0 ;;
		*) return 1 ;;
	esac
}

run() {
	case "$1" in
		mmcli) shift; mm "$@" ;;
		android) shift; android "$@" ;;
		linux) linux "$2" "$3" ;;
		nmcli) shift; nm "$@" ;;
		wifi-connect) wifi_connect "$2" "$3" ;;
		btctl) shift; btctl "$@" ;;
		bt) onoff "svc bluetooth" "$2" ;;
		airplane) onoff "cmd connectivity airplane-mode" "$2" ;;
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
	id=$1
	d=$Q/in/$id
	n=$(g cat "$d/n") || return
	case "$n" in [1-9]|1[0-2]) ;; *) return ;; esac
	i=1
	set --
	while [ $i -le "$n" ]; do
		set -- "$@" "$(g cat "$d/$i")"
		i=$((i + 1))
	done
	# root-only folder: the output is collected where the shell cannot interfere
	out=$ROOT$Q/out-$id
	run "$@" > "$out" 2> "$out.err"
	rc=$?
	g tee "$d/out" < "$out" >/dev/null
	g tee "$d/err" < "$out.err" >/dev/null
	rm -f "$out" "$out.err"
	g sh -c 'echo "$1" 1<>"$2"' sh "$rc" "$d/done"
}

log "broker starting"
# the container of versions before the rename: a second, stray "cheipOS apps"
for p in org.cheipos.android.apps org.cheipos.android; do
	pm path $p >/dev/null 2>&1 && log "removing old $p: $(pm uninstall $p 2>&1)"
done
if engine; then sync_apps; else log "engine not installed: no Android apps"; fi
# what the phone says about sound, Wi-Fi and Bluetooth, for a bug report
diag() {
	sleep 90
	{
		echo "== $(getprop ro.product.model) Android $(getprop ro.build.version.release)"
		echo "== sound"; cat "$H/.cache/cheip-sound.log" 2>/dev/null
		ls $ROOT/usr/lib/gstreamer-1.0 | grep -E 'pulse|alsa|autodetect'
		echo "== location $(settings get secure location_mode)"
		echo "== wifi"; cmd wifi status 2>&1 | head -5
		cmd wifi start-scan 2>&1
		sleep 8
		cmd wifi list-scan-results 2>&1 | wc -l
		echo "app sees $(content read --uri content://io.github.ibralyam.cheipos.bt/wifi 2>/dev/null | wc -l) networks"
		echo "== bluetooth $(settings get global bluetooth_on)"
		bt_app scan/6 | wc -l
		dumpsys package io.github.ibralyam.cheipos | grep -E 'BLUETOOTH|LOCATION' | grep granted
		echo "== broker"; tail -n 30 $STATE/broker.log
	} > $STATE/diag.log 2>&1
	cp $STATE/diag.log /sdcard/Download/cheipos-diag.log
}
diag &
exec 9<>"$ROOT$Q/fifo"
while read -r id <&9; do
	case "$id" in r.*[!A-Za-z0-9]*) ;; r.??????) handle "$id" & ;; esac
done
