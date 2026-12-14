#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
WALLET_REFEICAO="10000000-0000-0000-0000-000000000001"
LOCAL_PASSWORD="password"

if ! command -v curl >/dev/null 2>&1; then
  echo "[ERRO] curl não encontrado no PATH." >&2
  exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
  echo "[ERRO] python3 não encontrado no PATH." >&2
  exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

# Executa requisição HTTP e grava corpo em TMP_DIR/body e headers em TMP_DIR/headers; imprime status HTTP.
http_call() {
  local method="$1"
  local path="$2"
  shift 2
  curl -sS -D "${TMP_DIR}/headers" -o "${TMP_DIR}/body" -w '%{http_code}' \
    -X "$method" "${BASE_URL}${path}" "$@"
}

assert_status() {
  local actual="$1"
  local expected="$2"
  local label="$3"
  if [[ "$actual" != "$expected" ]]; then
    echo "[ERRO] ${label}: esperado HTTP ${expected}, recebido HTTP ${actual}" >&2
    cat "${TMP_DIR}/body" >&2 || true
    echo >&2
    exit 1
  fi
}

login() {
  local username="$1"
  local status
  status="$(http_call POST "/auth/login" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"${username}\",\"password\":\"${LOCAL_PASSWORD}\"}")"
  assert_status "$status" "200" "Login ${username}"
  python3 -I -c '
import json, sys
data = json.load(open(sys.argv[1]))
token = data.get("accessToken", "")
assert data.get("tokenType") == "Bearer" and token.count(".") == 2, "JWT invalido"
print(token)
' "${TMP_DIR}/body"
}

echo "== 0. Verificando API em ${BASE_URL} =="
status="$(http_call GET "/v3/api-docs")"
assert_status "$status" "200" "GET /v3/api-docs"
cp "${TMP_DIR}/body" "${TMP_DIR}/openapi.json"
echo "[OK] OpenAPI disponível em ${BASE_URL}/v3/api-docs"

echo "== 1. Login nos perfis fictícios (seed local) =="
TOKEN_RH="$(login "rh.demo@example.invalid")"
TOKEN_COLAB="$(login "colaborador.demo@example.invalid")"
TOKEN_ESTAB="$(login "estabelecimento.demo@example.invalid")"
echo "[OK] Tokens emitidos: RH (len=${#TOKEN_RH}), COLABORADOR (len=${#TOKEN_COLAB}), ESTABELECIMENTO (len=${#TOKEN_ESTAB})"

echo "== 2. Crédito em carteira REFEICAO (RH) =="
status="$(http_call POST "/carteiras/${WALLET_REFEICAO}/creditos" \
  -H "Authorization: Bearer ${TOKEN_RH}" \
  -H 'Content-Type: application/json' \
  -d '{"valorCentavos":5000}')"
assert_status "$status" "201" "POST /carteiras/{id}/creditos"
echo "[OK] Crédito 201: $(cat "${TMP_DIR}/body")"

echo "== 3. Consulta de saldo (COLABORADOR) =="
status="$(http_call GET "/carteiras/me/saldo" \
  -H "Authorization: Bearer ${TOKEN_COLAB}")"
assert_status "$status" "200" "GET /carteiras/me/saldo"
SALDO_ANTES="$(python3 -I -c '
import json, sys
items = json.load(open(sys.argv[1]))
target = sys.argv[2]
for item in items:
    if item["carteiraId"] == target:
        print(item["saldoCentavos"])
        sys.exit(0)
sys.exit(1)
' "${TMP_DIR}/body" "${WALLET_REFEICAO}")"
echo "[OK] Saldo atual da carteira REFEICAO: ${SALDO_ANTES} centavos"

echo "== 4. Consulta de extrato paginado (COLABORADOR) =="
status="$(http_call GET "/carteiras/me/extrato?page=0&size=5" \
  -H "Authorization: Bearer ${TOKEN_COLAB}")"
assert_status "$status" "200" "GET /carteiras/me/extrato"
python3 -I -c '
import json, sys
p = json.load(open(sys.argv[1]))
total = p["totalElements"]
count = len(p["content"])
print(f"[OK] Extrato: totalElements={total}, retornados={count}")
' "${TMP_DIR}/body"

echo "== 5. Compra em estabelecimento REFEICAO (ESTABELECIMENTO) =="
RUN_SUFFIX="$(date +%s)-$$"
IDEMP_KEY="demo-compra-${RUN_SUFFIX}"
COMPRA_PAYLOAD="{\"carteiraId\":\"${WALLET_REFEICAO}\",\"valorCentavos\":2000}"

status="$(http_call POST "/compras" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: ${IDEMP_KEY}" \
  -H 'Content-Type: application/json' \
  -d "${COMPRA_PAYLOAD}")"
assert_status "$status" "201" "POST /compras"
COMPRA_SNAPSHOT="$(cat "${TMP_DIR}/body")"
COMPRA_ID="$(python3 -I -c 'import json, sys; print(json.loads(sys.argv[1])["lancamentoId"])' "${COMPRA_SNAPSHOT}")"
echo "[OK] Compra 201 (lancamentoId=${COMPRA_ID}): ${COMPRA_SNAPSHOT}"

echo "== 6. Repetição idempotente (mesma Idempotency-Key e mesmo corpo) =="
status="$(http_call POST "/compras" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: ${IDEMP_KEY}" \
  -H 'Content-Type: application/json' \
  -d "${COMPRA_PAYLOAD}")"
assert_status "$status" "201" "POST /compras (replay idempotente)"
REPLAY_BODY="$(cat "${TMP_DIR}/body")"
if [[ "${REPLAY_BODY}" != "${COMPRA_SNAPSHOT}" ]]; then
  echo "[ERRO] Replay idempotente divergiu do snapshot original!" >&2
  echo "  original: ${COMPRA_SNAPSHOT}" >&2
  echo "  replay:   ${REPLAY_BODY}" >&2
  exit 1
fi
echo "[OK] Replay 201 devolveu exatamente o mesmo snapshot sem novo débito."

echo "== 7. Compra com nova chave excedendo saldo (esperado 422 ProblemDetail) =="
status="$(http_call GET "/carteiras/me/saldo" \
  -H "Authorization: Bearer ${TOKEN_COLAB}")"
assert_status "$status" "200" "GET /carteiras/me/saldo (pós-compra)"
SALDO_DEPOIS="$(python3 -I -c '
import json, sys
items = json.load(open(sys.argv[1]))
target = sys.argv[2]
for item in items:
    if item["carteiraId"] == target:
        print(item["saldoCentavos"])
        sys.exit(0)
sys.exit(1)
' "${TMP_DIR}/body" "${WALLET_REFEICAO}")"
VALOR_EXCESSIVO="$((SALDO_DEPOIS + 10000))"

status="$(http_call POST "/compras" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: demo-saldo-insuficiente-${RUN_SUFFIX}" \
  -H 'Content-Type: application/json' \
  -d "{\"carteiraId\":\"${WALLET_REFEICAO}\",\"valorCentavos\":${VALOR_EXCESSIVO}}")"
assert_status "$status" "422" "POST /compras (saldo insuficiente)"
echo "[OK] Saldo insuficiente rejeitado com HTTP 422: $(cat "${TMP_DIR}/body")"

echo "== 8. Estorno condicional (/compras/{id}/estorno) =="
HAS_REFUND="$(python3 -I -c '
import json, sys
spec = json.load(open(sys.argv[1]))
paths = spec.get("paths", {})
print("yes" if any(p.startswith("/compras/") and p.endswith("/estorno") for p in paths) else "no")
' "${TMP_DIR}/openapi.json")"

if [[ "${HAS_REFUND}" == "yes" ]]; then
  status="$(http_call POST "/compras/${COMPRA_ID}/estorno" \
    -H "Authorization: Bearer ${TOKEN_ESTAB}")"
  if [[ "$status" != "200" && "$status" != "201" ]]; then
    echo "[ERRO] POST /compras/${COMPRA_ID}/estorno: esperado 200 ou 201, recebido ${status}" >&2
    cat "${TMP_DIR}/body" >&2 || true
    exit 1
  fi
  echo "[OK] Estorno (${status}): $(cat "${TMP_DIR}/body")"

  status="$(http_call POST "/compras/${COMPRA_ID}/estorno" \
    -H "Authorization: Bearer ${TOKEN_ESTAB}")"
  assert_status "$status" "409" "POST /compras/${COMPRA_ID}/estorno (estorno duplo)"
  echo "[OK] Estorno duplo rejeitado com HTTP 409: $(cat "${TMP_DIR}/body")"
else
  echo "[INFO] Endpoint /compras/{id}/estorno ainda não disponível no OpenAPI; bloco de estorno pulado."
fi

echo "== Demo concluída com sucesso =="
