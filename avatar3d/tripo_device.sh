#!/usr/bin/env bash
set -euo pipefail
REG=$(curl -sS -X POST https://oauth.tripo3d.ai/oauth2/register \
  -H 'Content-Type: application/json' \
  -d '{"client_name":"charakuru-self","grant_types":["authorization_code","refresh_token","urn:ietf:params:oauth:grant-type:device_code"],"response_types":["code"],"token_endpoint_auth_method":"none","redirect_uris":["http://127.0.0.1:8766/cb"]}')
echo "REG $REG"
CID=$(echo "$REG" | python3 -c 'import sys,json;print(json.load(sys.stdin).get("client_id",""))')
echo "CLIENT_ID=$CID"
if [ -z "$CID" ]; then exit 1; fi
SCOPE='asset:read asset:download asset:upload asset:create asset:edit task:read task:cancel canvas:read canvas:edit canvas:run canvas:delete billing:read offline_access'
DEV=$(curl -sS -X POST https://oauth.tripo3d.ai/oauth2/device/auth \
  -H 'Content-Type: application/x-www-form-urlencoded' \
  --data-urlencode "client_id=$CID" \
  --data-urlencode "scope=$SCOPE")
echo "DEV $DEV"
