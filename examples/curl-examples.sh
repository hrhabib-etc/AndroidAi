#!/usr/bin/env bash
# AndroidAi gateway examples with curl.
# Usage:  BASE=http://192.168.1.50:8080 API_KEY=sk-androidai-... bash curl-examples.sh
set -u

BASE="${BASE:-http://127.0.0.1:8080}"
KEY="${API_KEY:-}"
AUTH=()
if [ -n "$KEY" ]; then
  AUTH=(-H "Authorization: Bearer $KEY")
fi

echo "== GET /health (no auth needed)"
curl -s "$BASE/health"
echo; echo

echo "== GET /v1/models"
curl -s "${AUTH[@]}" "$BASE/v1/models"
echo; echo

echo "== GET /v1/device (phone profile + recommended model)"
curl -s "${AUTH[@]}" "$BASE/v1/device"
echo; echo

echo "== POST /v1/chat/completions (normal)"
curl -s "${AUTH[@]}" -H "Content-Type: application/json" \
  -d '{"model":"androidai-local","messages":[{"role":"user","content":"Explain gravity in one sentence."}],"temperature":0.7,"max_tokens":128}' \
  "$BASE/v1/chat/completions"
echo; echo

echo "== POST /v1/chat/completions (streaming SSE, -N disables buffering)"
curl -sN "${AUTH[@]}" -H "Content-Type: application/json" \
  -d '{"messages":[{"role":"user","content":"Write a haiku about rain."}],"stream":true,"max_tokens":128}' \
  "$BASE/v1/chat/completions"
echo; echo

echo "== POST /v1/completions (raw prompt)"
curl -s "${AUTH[@]}" -H "Content-Type: application/json" \
  -d '{"prompt":"The capital of France is","max_tokens":32,"temperature":0}' \
  "$BASE/v1/completions"
echo
