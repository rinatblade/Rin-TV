#!/usr/bin/env bash
# Скачивает 20 шрифтов с кириллицей (Google Fonts, лицензия OFL) в assets приложения.
set -u
OUT="app/src/main/assets/fonts"
mkdir -p "$OUT"
ok=0
while IFS='|' read -r file family; do
  [ -z "$file" ] && continue
  css=$(curl -fsSL "https://fonts.googleapis.com/css?family=${family}&subset=cyrillic" || true)
  url=$(printf '%s' "$css" | grep -o 'https://[^)]*\.ttf' | head -n1)
  if [ -n "$url" ] && curl -fsSL "$url" -o "$OUT/${file}.ttf"; then
    ok=$((ok+1)); echo "OK   $family"
  else
    echo "FAIL $family"
  fi
done <<'EOF'
roboto|Roboto
pt_sans|PT+Sans
pt_serif|PT+Serif
open_sans|Open+Sans
noto_serif|Noto+Serif
montserrat|Montserrat
oswald|Oswald
ubuntu|Ubuntu
lora|Lora
playfair|Playfair+Display
merriweather|Merriweather
exo2|Exo+2
comfortaa|Comfortaa
jura|Jura
russo_one|Russo+One
marck_script|Marck+Script
philosopher|Philosopher
neucha|Neucha
pacifico|Pacifico
rubik|Rubik
EOF
echo "Скачано шрифтов: $ok из 20"
ls -la "$OUT"
