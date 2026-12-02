#!/data/data/com.termux/files/usr/bin/bash
# Tillbaka till vanliga YouTube: tar bort SmartTube och ser till att YouTube-appen är påslagen.
#   bash <(curl -fsSL https://raw.githubusercontent.com/cruzin4bruzinrl-code/enkelhem/main/tv/youtube.sh)
[ -f ~/.tvconf ] && . ~/.tvconf
adb connect "$ADDR" >/dev/null 2>&1
adb -s "$ADDR" get-state >/dev/null 2>&1 || { printf '\033[31mInte ansluten till %s. Kör: tvbox NAMN IP:PORT\033[0m\n' "$ADDR"; exit 1; }
S(){ adb -s "$ADDR" shell "$@" </dev/null 2>&1 | tr -d '\r'; }
for p in $(S pm list packages | grep -i smarttube | cut -d: -f2); do S pm uninstall $p >/dev/null && printf '  \033[32m✓\033[0m %s borttagen\n' "$p"; done
S pm enable com.google.android.youtube.tv >/dev/null 2>&1
if S pm list packages | grep -q com.google.android.youtube.tv; then printf '  \033[32m✓\033[0m Vanliga YouTube är på – YouTube-knappen i Hem öppnar den\n'
else printf '  \033[31m✗\033[0m YouTube-appen saknas – installera den från Google Play på tv:n\n'; fi
S am force-stop se.cruzi.tvhem; S am start -n se.cruzi.tvhem/.HomeActivity >/dev/null
