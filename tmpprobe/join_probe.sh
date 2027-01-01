#!/usr/bin/env bash
set -uo pipefail
UA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36'
curl -sS -m 40 -A "$UA" -c /tmp/cj.txt https://huggingface.co/join -o /tmp/join.html
echo "bytes: $(wc -c < /tmp/join.html)"
echo "--- fields ---"
grep -oE 'name="[a-zA-Z_]+"|id="[a-zA-Z_]+"' /tmp/join.html | sort | uniq -c | sort -rn | head -30
echo "--- captcha hits ---"
grep -oiE 'hcaptcha[^"<> ]{0,60}|recaptcha[^"<> ]{0,60}|captcha[a-zA-Z]*[^,}]{0,60}' /tmp/join.html | sort | uniq -c | head -25
echo "--- api hints ---"
grep -oE '(/api/[a-zA-Z/_-]+)' /tmp/join.html | sort | uniq -c | head -20
echo "--- csrf ---"
grep -oE 'csrf[^>]{0,80}' /tmp/join.html | head -5
