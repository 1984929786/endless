#!/usr/bin/env bash
UA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36'
code=$(curl -sSL -m 40 -A "$UA" -c /tmp/cj.txt -o /tmp/join.html -w '%{http_code}' https://huggingface.co/join)
echo "http: $code bytes: $(wc -c < /tmp/join.html)"
echo "--- scripts/api hints ---"
grep -oE '(/api/[a-zA-Z0-9/_.-]+)' /tmp/join.html | sort | uniq -c | head -20
echo "--- captcha hits ---"
grep -oiE 'hcaptcha|captchaId|recaptcha' /tmp/join.html | sort | uniq -c | head
echo "--- form fields ---"
grep -oE '<(input|form)[^>]{0,200}' /tmp/join.html | head -20
echo "--- title ---"
grep -oiE '<title>[^<]*</title>' /tmp/join.html
