#!/data/data/com.termux/files/usr/bin/bash
# YouTube utan reklam: installerar SmartTube (öppen källkod, github.com/yuliskov/SmartTube) på boxen.
# Den blockerar reklam och hoppar över sponsorinslag. Hem visar den sedan som YouTube i dockan.
#   bash <(curl -fsSL https://raw.githubusercontent.com/cruzin4bruzinrl-code/enkelhem/main/tv/smarttube.sh)
[ -f ~/.tvconf ] && . ~/.tvconf
adb connect "$ADDR" >/dev/null 2>&1
adb -s "$ADDR" get-state >/dev/null 2>&1 || { printf '\033[31mInte ansluten till %s. Kör: tvbox NAMN IP:PORT\033[0m\n' "$ADDR"; exit 1; }
S(){ adb -s "$ADDR" shell "$@" </dev/null 2>&1 | tr -d '\r'; }
ABI=$(S getprop ro.product.cpu.abi)
echo "Box: $ADDR ($ABI)"
# The newest build from the developer's GitHub (incl. beta): YouTube changes often and older builds stop playing.
# Its crash reports go to Firebase, which the box's AdGuard DNS (integritetsskyddet) blocks.
# "bash smarttube.sh fdroid" = the F-Droid build without any reporting, but it is often weeks behind.
if [ "$1" = "fdroid" ]; then
VC=$(curl -fsSL https://f-droid.org/api/v1/packages/app.smarttube.fdroid 2>/dev/null | grep -oE '"suggestedVersionCode": *[0-9]+' | grep -oE '[0-9]+$')
if [ -n "$VC" ] && curl -fsSL -o $PREFIX/tmp/smarttube.apk "https://f-droid.org/repo/app.smarttube.fdroid_$VC.apk"; then
  S pm list packages | grep -oE 'com\.(liskovsoft|teamsmart)[^ ]*smarttube[^ ]*' | while read p; do S pm uninstall "$p" >/dev/null; done
  adb -s "$ADDR" install -r $PREFIX/tmp/smarttube.apk </dev/null | tail -1; exit 0
fi; fi
S pm uninstall app.smarttube.fdroid >/dev/null 2>&1 && echo "Tog bort den gamla F-Droid-versionen (den spelade inte)"
J=$(curl -fsSL "https://api.github.com/repos/yuliskov/SmartTube/releases?per_page=3") || { echo "Kunde inte nå GitHub"; exit 1; }
URLS=$(echo "$J" | grep -oE '"browser_download_url": *"[^"]+\.apk"' | cut -d'"' -f4)
case "$ABI" in arm64*) PREF="arm64";; *) PREF="armeabi";; esac
U=$(echo "$URLS" | grep -i "$PREF" | head -1)
[ -z "$U" ] && U=$(echo "$URLS" | grep -i armeabi | head -1)
[ -z "$U" ] && U=$(echo "$URLS" | grep -i "$PREF" | head -1)
[ -z "$U" ] && U=$(echo "$URLS" | head -1)
[ -z "$U" ] && { echo "Hittade ingen app att hämta"; exit 1; }
echo "Hämtar $(basename "$U")…"
curl -fsSL -o $PREFIX/tmp/smarttube.apk "$U" || { echo "Nedladdningen misslyckades"; exit 1; }
adb -s "$ADDR" install -r $PREFIX/tmp/smarttube.apk </dev/null | tail -1
if S pm list packages | grep -qi smarttube; then
  printf '\033[32m✓ SmartTube installerad.\033[0m YouTube-knappen i Hem öppnar den nu.\n'
  echo "Första gången: logga in med telefonen (den visar en kod) om du vill ha dina prenumerationer."
else printf '\033[31m✗ Installationen gick inte\033[0m\n'; fi
