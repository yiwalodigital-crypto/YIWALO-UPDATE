#!/data/data/com.termux/files/usr/bin/bash
# Compile, signe et publie une mise à jour YIWALO TUNNEL sur GitHub.
# Usage :            bash publier.sh "- ce qui change dans cette version"
# Reprise d'envoi :  REPRISE=1 bash publier.sh "- ce qui change"   (sans recompiler : l'APK signé existe déjà)
# La version (versionName / versionCode) est lue dans app/build.gradle.
set -e
cd ~/YIWALO-TUNNEL

REPO="yiwalodigital-crypto/YIWALO-UPDATE"
V=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle | head -1)
C=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' app/build.gradle | head -1)
NOTES="${1:-- Améliorations et corrections}"
APK=~/YIWALO-Tunnel-$V.apk
NOMAPK="YIWALO-Tunnel-$V.apk"
[ -n "$V" ] && [ -n "$C" ] || { echo "Version introuvable dans app/build.gradle"; exit 1; }
echo "==> Publication de la version $V (code $C)"

# Relance une commande si le réseau mobile coupe (messages sur stderr pour ne pas polluer les résultats)
retry() {
  local n=0
  until "$@"; do
    n=$((n+1))
    [ "$n" -ge 6 ] && return 1
    echo "   ... réseau instable, nouvelle tentative ($n/5)" >&2
    sleep 4
  done
}

# On vérifie GitHub AVANT de compiler pour ne pas perdre 3 minutes si internet ne marche pas.
for H_ in https://api.github.com https://uploads.github.com; do
  if ! curl -s -m 20 -o /dev/null "$H_"; then
    echo "!! Pas d'accès à $H_. Vérifie ta connexion (idéalement en Wi-Fi),"
    echo "   désactive le VPN YIWALO, puis relance."
    exit 1
  fi
done

if [ -z "$REPRISE" ]; then
  echo "==> 1/5 Compilation"
  gradle assembleRelease

  echo "==> 2/5 Alignement et signature (le mot de passe de la clé va être demandé)"
  zipalign -p -f 4 app/build/outputs/apk/release/app-release-unsigned.apk ~/YIWALO-aligne.apk
  apksigner sign --ks ~/YIWALO-TUNNEL/yiwalo-release.jks --ks-key-alias yiwalo \
    --out "$APK" ~/YIWALO-aligne.apk
  rm -f ~/YIWALO-aligne.apk
else
  echo "==> Reprise : on garde l'APK déjà signé ($APK)"
  [ -f "$APK" ] || { echo "APK introuvable : lance sans REPRISE=1"; exit 1; }
fi
apksigner verify --print-certs "$APK" | head -3
cp "$APK" ~/storage/downloads/ 2>/dev/null || true
TAILLE=$(stat -c %s "$APK")
H=$(sha256sum "$APK" | cut -d' ' -f1)

echo "==> 3/5 Release GitHub v$V"
# supprime un brouillon laissé par un envoi interrompu
for ID in $(gh api "repos/$REPO/releases" --jq ".[] | select(.draft and .tag_name==\"v$V\") | .id" 2>/dev/null | grep -E '^[0-9]+$' || true); do
  gh api -X DELETE "repos/$REPO/releases/$ID" > /dev/null && echo "   ancien brouillon supprimé"
done
# crée la release (sans fichier), ou réutilise celle qui existe déjà
RID=$(gh api "repos/$REPO/releases/tags/v$V" --jq .id 2>/dev/null | grep -E '^[0-9]+$' || true)
if [ -z "$RID" ]; then
  echo "   création de la release v$V"
  retry gh release create "v$V" --repo "$REPO" --title "v$V" --notes "$NOTES" > /dev/null
  RID=$(retry gh api "repos/$REPO/releases/tags/v$V" --jq .id 2>/dev/null | grep -E '^[0-9]+$' || true)
fi
if [ -z "$RID" ]; then
  echo "!! Release v$V introuvable sur GitHub après création. Relance dans un instant."
  exit 1
fi
echo "   release n° $RID"

# envoi de l'APK avec curl (plus fiable que gh sur le réseau mobile), vérifié par la taille
taille_en_ligne() {
  gh api "repos/$REPO/releases/$RID/assets" \
    --jq ".[] | select(.name==\"$NOMAPK\" and .state==\"uploaded\") | .size" 2>/dev/null | grep -E '^[0-9]+$' || true
}
TOKEN=$(gh auth token)
echo "   envoi de $NOMAPK ($((TAILLE/1048576)) Mo)"
OK=0
for i in 1 2 3 4 5 6; do
  if [ "$(taille_en_ligne)" = "$TAILLE" ]; then OK=1; break; fi
  # retire un fichier incomplet éventuel avant de renvoyer
  for AID in $(gh api "repos/$REPO/releases/$RID/assets" --jq ".[] | select(.name==\"$NOMAPK\") | .id" 2>/dev/null | grep -E '^[0-9]+$' || true); do
    gh api -X DELETE "repos/$REPO/releases/assets/$AID" > /dev/null 2>&1 || true
  done
  echo "   tentative $i/6"
  curl -fS --progress-bar -L -m 3600 -X POST \
    -H "Authorization: Bearer $TOKEN" \
    -H "Accept: application/vnd.github+json" \
    -H "Content-Type: application/vnd.android.package-archive" \
    --data-binary @"$APK" \
    "https://uploads.github.com/repos/$REPO/releases/$RID/assets?name=$NOMAPK" -o /dev/null || true
  sleep 3
done
if [ "$OK" != 1 ] && [ "$(taille_en_ligne)" = "$TAILLE" ]; then OK=1; fi
if [ "$OK" != 1 ]; then
  echo "!! L'APK n'a pas pu être envoyé en entier. Passe en Wi-Fi puis relance :"
  echo "   REPRISE=1 bash publier.sh \"$NOTES\""
  exit 1
fi
echo "   APK en ligne, taille vérifiée"

echo "==> 4/5 update.json"
V="$V" C="$C" H="$H" NOTES="$NOTES" REPO="$REPO" python3 - <<'PY'
import json, os
d = {
    "versionCode": int(os.environ["C"]),
    "versionName": os.environ["V"],
    "apkUrl": "https://github.com/%s/releases/download/v%s/YIWALO-Tunnel-%s.apk"
              % (os.environ["REPO"], os.environ["V"], os.environ["V"]),
    "sha256": os.environ["H"],
    "changelog": os.environ["NOTES"],
    "force": False,
}
open("update.json", "w", encoding="utf-8").write(json.dumps(d, indent=2, ensure_ascii=False) + "\n")
PY
cat update.json

echo "==> 5/5 Envoi de update.json (c'est ce fichier que les applications lisent)"
SHA_JSON=$(retry gh api "repos/$REPO/contents/update.json" --jq .sha)
retry gh api -X PUT "repos/$REPO/contents/update.json" \
  -f message="release $V" -f content="$(base64 -w0 update.json)" \
  -f sha="$SHA_JSON" > /dev/null

echo "==> Terminé : version $V publiée. Ouvre l'ancienne version de l'app pour tester la mise à jour."
