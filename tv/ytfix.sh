#!/data/data/com.termux/files/usr/bin/bash
# Felsöker SmartTube helt själv: uppdaterar, provspelar en video, rensar, testar utan DNS-skydd och visar felen.
#   bash <(curl -fsSL https://raw.githubusercontent.com/cruzin4bruzinrl-code/enkelhem/main/tv/ytfix.sh)
RAW=https://raw.githubusercontent.com/cruzin4bruzinrl-code/enkelhem/main/tv
[ -f ~/.tvconf ] && . ~/.tvconf
adb connect "$ADDR" >/dev/null 2>&1
adb -s "$ADDR" get-state >/dev/null 2>&1 || { printf '\033[31mInte ansluten till %s. Kör: tvbox NAMN IP:PORT\033[0m\n' "$ADDR"; exit 1; }
S(){ adb -s "$ADDR" shell "$@" </dev/null 2>&1 | tr -d '\r'; }
ok(){ printf '  \033[32m✓\033[0m %s\n' "$*"; }
no(){ printf '  \033[31m✗\033[0m %s\n' "$*"; }
VID="https://www.youtube.com/watch?v=aqz-KE-bpKQ"   # Big Buck Bunny (Blender, fri licens)

echo "1. Senaste SmartTube"
curl -fsSL "$RAW/smarttube.sh?v=$RANDOM" | bash 2>&1 | tail -2
P=$(S pm list packages | grep -i smarttube | head -1 | cut -d: -f2)
[ -z "$P" ] && { no "SmartTube finns inte på boxen"; exit 1; }
ok "$P version $(S dumpsys package $P | grep -m1 versionName | cut -d= -f2)"

# plays a test video and reports whether the player really runs (media session = playing, position moving)
play(){
  UID=$(S dumpsys package $P | grep -m1 -oE 'userId=[0-9]+' | cut -d= -f2)
  S am force-stop $P; S logcat -c
  S am start -a android.intent.action.VIEW -d "$VID" -p $P >/dev/null
  # the player really runs when the app has an audio player in state "started" (sound is coming out)
  for i in $(seq 1 15); do sleep 3
    S dumpsys audio | grep -E "u/pid:$UID/" | grep -q "state:started" && return 0
    S dumpsys media_session | grep -A12 "package=$P" | grep -q 'state=3' && return 0
  done; return 1; }
errs(){ S logcat -d 2>/dev/null | grep -iE "$P|exoplayer|HttpDataSource|PlaybackException|response code|403|sabr|potoken" | grep -iE "error|exception|403|fail|denied" | tail -6 | sed 's/^/     /'; }

echo; echo "2. Provspelar en video"
if play; then ok "Videon spelar – SmartTube fungerar"; S input keyevent KEYCODE_HOME; exit 0; fi
no "Buffrar"; errs

echo; echo "3. Rensar SmartTubes gamla data och provar igen"
S pm clear $P >/dev/null
if play; then ok "Videon spelar nu (logga in igen i SmartTube om du vill ha prenumerationerna)"; S input keyevent KEYCODE_HOME; exit 0; fi
no "Buffrar fortfarande"; errs

echo; echo "4. Provar utan reklamskyddet (DNS)"
OLD=$(S settings get global private_dns_mode)
S settings put global private_dns_mode opportunistic; sleep 2
if play; then
  ok "Spelar utan DNS-skyddet – det var skyddet som stoppade SmartTube"
  echo "   Skyddet är avstängt nu så att YouTube fungerar. Skicka den här bilden till Claude så öppnas bara det som behövs."
  S input keyevent KEYCODE_HOME; exit 0
fi
S settings put global private_dns_mode "${OLD:-hostname}"
no "Buffrar även utan skyddet (skyddet är på igen)"; errs

echo
echo "Slutsats: felet sitter i SmartTube/YouTube just nu, inte i boxen."
echo "Använd vanliga YouTube-appen tills en ny SmartTube kommer – kör sedan detta kommando igen."
echo "Skicka en bild av raderna ovan till Claude."
S input keyevent KEYCODE_HOME
