#!/usr/bin/env bash
UA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36'
echo "== GET /join =="
curl -sS -D - -o /tmp/j.html -m 30 -A "$UA" -H 'Accept: text/html,application/xhtml+xml' https://huggingface.co/join | head -12
echo "bs=$(wc -c < /tmp/j.html)"
echo "== POST /api/join (dummy) =="
curl -sS -m 30 -A "$UA" -H 'Content-Type: application/json' -d '{"username":"zzz_probe_9876","email":"zzz_probe_9876@example.com","password":"Xy9!probePassw0rd","captchaId":"x"}' https://huggingface.co/api/join | head -c 600
echo
echo "== POST /join form (dummy) =="
curl -sS -m 30 -A "$UA" -X POST -d 'username=zzz_probe_9876&email=zzz_probe_9876@example.com&password=Xy9!probePassw0rd' https://huggingface.co/join | head -c 400
echo
echo "== GET /login =="
curl -sS -o /tmp/l.html -w '%{http_code} %{size_download}\n' -m 30 -A "$UA" https://huggingface.co/login
grep -oiE 'hcaptcha|captcha' /tmp/l.html | sort | uniq -c | head
