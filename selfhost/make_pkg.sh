#!/bin/sh
# 자체 설치형 패키지 만들기 (저장소 루트에서 실행: sh selfhost/make_pkg.sh [출력폴더])
#  - 화면(index.html·login.html)·API·이미지·자료를 묶고, 외부 CDN(Leaflet)을 패키지 안으로 넣는다
#  - 결과: <출력폴더>/gwfood/ 와 <출력폴더>/gwfood-server-<날짜>.zip
set -e
R=$(cd "$(dirname "$0")/.." && pwd); OUT=${1:-"$R/../pkg"}; P="$OUT/gwfood"
rm -rf "$P"; mkdir -p "$P/public/data" "$P/public/vendor/leaflet" "$P/public/downloads"
# 서버·설치 도구
cp -r "$R/selfhost/server" "$P/server"
for f in package.json Dockerfile docker-compose.yml .dockerignore .env.example README.md install_linux.sh 설치_윈도우.bat 실행_윈도우.bat 자동시작등록_윈도우.bat 자료백업_윈도우.bat; do cp "$R/selfhost/$f" "$P/"; done
chmod +x "$P/install_linux.sh"
# API·화면
cp -r "$R/api" "$P/api"
cp "$R/login.html" "$R/robots.txt" "$R/favicon.ico" "$P/public/"
cp -r "$R/img" "$P/public/img"
cp "$R/vendor/qrcode.min.js" "$P/public/vendor/"
cp "$R/data/orders-demo.json" "$R/data/org.json" "$R/data/std-food.gz.b64.txt" "$R/data/korea-sgg.json" "$P/public/data/"
cp "$R/downloads/"* "$P/public/downloads/" 2>/dev/null || true
# Leaflet 1.9.4 (npm 공식 패키지) — 인터넷이 막힌 내부망에서도 지도 화면이 뜨도록
T=$(mktemp -d); (cd "$T" && npm pack leaflet@1.9.4 --silent >/dev/null && tar xzf leaflet-1.9.4.tgz)
cp "$T/package/dist/leaflet.js" "$P/public/vendor/leaflet/"; cp -r "$T/package/dist/images" "$P/public/vendor/leaflet/"; cp "$T/package/LICENSE" "$P/public/vendor/leaflet/LICENSE"; rm -rf "$T"
# SheetJS xlsx 0.18.5 (npm 공식 패키지) — 내부망에서도 엑셀 업로드(계정 일괄 등록·출고 데이터·도내산 현황)가 되도록
mkdir -p "$P/public/vendor/xlsx"; T=$(mktemp -d); (cd "$T" && npm pack xlsx@0.18.5 --silent >/dev/null && tar xzf xlsx-0.18.5.tgz)
cp "$T/package/dist/xlsx.full.min.js" "$P/public/vendor/xlsx/"; cp "$T/package/LICENSE" "$P/public/vendor/xlsx/LICENSE"; rm -rf "$T"
python3 - "$R/index.html" "$P/public/index.html" <<'PY'
import sys,re
s=open(sys.argv[1],encoding='utf-8').read()
s=s.replace('https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.js','/vendor/leaflet/leaflet.js')
s=s.replace('https://cdnjs.cloudflare.com/ajax/libs/xlsx/0.18.5/xlsx.full.min.js','/vendor/xlsx/xlsx.full.min.js')
s=re.sub(r'window\.VWORLD_KEY="[^"]*"','window.VWORLD_KEY="__VWORLD_KEY__"',s,count=1)
s=re.sub(r'\s(integrity|crossorigin)="[^"]*"(?=[^<]*vendor/leaflet)','',s)
open(sys.argv[2],'w',encoding='utf-8').write(s)
print('index', len(s), '| leaflet 내장', '/vendor/leaflet/leaflet.js' in s, '| xlsx 내장', s.count('/vendor/xlsx/xlsx.full.min.js'), 'cdn 남음', s.count('cdnjs.cloudflare.com'), '| 지도 키 자리', '__VWORLD_KEY__' in s)
PY
Z="$OUT/gwfood-server-$(date +%Y%m%d).zip"; rm -f "$Z"
(cd "$OUT" && zip -qr "$Z" gwfood -x 'gwfood/storage/*')
echo "패키지: $P"; echo "압축: $Z ($(du -h "$Z" | cut -f1))"
