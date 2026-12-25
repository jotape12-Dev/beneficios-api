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

http_call() {
  local method="$1"
  local path="$2"
  shift 2
  curl -sS --connect-timeout 5 -D "${TMP_DIR}/headers" -o "${TMP_DIR}/body" -w '%{http_code}' \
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

get_wallet_balance() {
  local token="$1"
  local wallet_id="$2"
  local status
  status="$(http_call GET "/carteiras/me/saldo" -H "Authorization: Bearer ${token}")"
  assert_status "$status" "200" "GET /carteiras/me/saldo"
  python3 -I -c '
import json, sys
items = json.load(open(sys.argv[1]))
target = sys.argv[2]
for item in items:
    if item["carteiraId"] == target:
        print(item["saldoCentavos"])
        sys.exit(0)
sys.exit(1)
' "${TMP_DIR}/body" "${wallet_id}"
}

echo "== 0. Verificando API em ${BASE_URL} =="
if ! status="$(http_call GET "/v3/api-docs" 2>/dev/null)"; then
  echo "[ERRO] API indisponível em ${BASE_URL}. Suba a aplicação (ex.: docker compose up -d --build --wait) e tente novamente." >&2
  exit 1
fi
assert_status "$status" "200" "GET /v3/api-docs"
echo "[OK] OpenAPI disponível em ${BASE_URL}/v3/api-docs"

echo "== 1. Login nos perfis fictícios (seed local) =="
TOKEN_RH="$(login "rh.demo@example.invalid")"
TOKEN_COLAB="$(login "colaborador.demo@example.invalid")"
TOKEN_ESTAB="$(login "estabelecimento.demo@example.invalid")"
echo "[OK] Tokens emitidos: RH (len=${#TOKEN_RH}), COLABORADOR (len=${#TOKEN_COLAB}), ESTABELECIMENTO (len=${#TOKEN_ESTAB})"

RUN_SUFFIX="$(date +%s)-$$"

echo "== 2. Crédito em carteira REFEICAO (RH), com repetição =="
credit() {
  http_call POST "/carteiras/${WALLET_REFEICAO}/creditos" \
    -H "Authorization: Bearer ${TOKEN_RH}" \
    -H "Idempotency-Key: demo-credito-${RUN_SUFFIX}" \
    -H 'Content-Type: application/json' \
    -d '{"valorCentavos":5000}'
}
status="$(credit)"
assert_status "$status" "201" "POST /carteiras/{id}/creditos"
CREDITO_SNAPSHOT="$(cat "${TMP_DIR}/body")"
echo "[OK] Crédito 201: ${CREDITO_SNAPSHOT}"
SALDO_POS_CREDITO="$(get_wallet_balance "${TOKEN_COLAB}" "${WALLET_REFEICAO}")"
status="$(credit)"
assert_status "$status" "201" "POST /carteiras/{id}/creditos (repetição)"
if [[ "$(cat "${TMP_DIR}/body")" != "${CREDITO_SNAPSHOT}" ]]; then
  echo "[ERRO] A repetição do crédito divergiu da resposta original!" >&2
  exit 1
fi
if [[ "$(get_wallet_balance "${TOKEN_COLAB}" "${WALLET_REFEICAO}")" != "${SALDO_POS_CREDITO}" ]]; then
  echo "[ERRO] A repetição do crédito mudou o saldo!" >&2
  exit 1
fi
echo "[OK] Repetição 201 devolveu a mesma resposta e não mudou o saldo."

echo "== 3. Consulta de saldo (COLABORADOR) =="
SALDO_ANTES="$(get_wallet_balance "${TOKEN_COLAB}" "${WALLET_REFEICAO}")"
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
  exit 1
fi
echo "[OK] Replay 201 devolveu exatamente o mesmo snapshot sem novo débito."

echo "== 7. Mesma Idempotency-Key com corpo diferente (esperado 409) =="
status="$(http_call POST "/compras" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: ${IDEMP_KEY}" \
  -H 'Content-Type: application/json' \
  -d "{\"carteiraId\":\"${WALLET_REFEICAO}\",\"valorCentavos\":2500}")"
assert_status "$status" "409" "POST /compras (conflito de idempotência)"
echo "[OK] Conflito 409: $(cat "${TMP_DIR}/body")"

echo "== 8. Compra com nova chave excedendo saldo (esperado 422) =="
SALDO_POS_COMPRA="$(get_wallet_balance "${TOKEN_COLAB}" "${WALLET_REFEICAO}")"
VALOR_EXCESSIVO="$((SALDO_POS_COMPRA + 10000))"
status="$(http_call POST "/compras" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: demo-saldo-insuficiente-${RUN_SUFFIX}" \
  -H 'Content-Type: application/json' \
  -d "{\"carteiraId\":\"${WALLET_REFEICAO}\",\"valorCentavos\":${VALOR_EXCESSIVO}}")"
assert_status "$status" "422" "POST /compras (saldo insuficiente)"
echo "[OK] Saldo insuficiente 422: $(cat "${TMP_DIR}/body")"

echo "== 9. Estorno da compra (ESTABELECIMENTO) =="
status="$(http_call POST "/compras/${COMPRA_ID}/estorno" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}")"
assert_status "$status" "201" "POST /compras/${COMPRA_ID}/estorno"
echo "[OK] Estorno 201: $(cat "${TMP_DIR}/body")"

echo "== 10. Segundo estorno da mesma compra (esperado 409) =="
status="$(http_call POST "/compras/${COMPRA_ID}/estorno" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}")"
assert_status "$status" "409" "POST /compras/${COMPRA_ID}/estorno (duplicado)"
echo "[OK] Estorno duplicado 409: $(cat "${TMP_DIR}/body")"

SALDO_FINAL="$(get_wallet_balance "${TOKEN_COLAB}" "${WALLET_REFEICAO}")"
if [[ "${SALDO_FINAL}" != "${SALDO_ANTES}" ]]; then
  echo "[ERRO] Saldo após estorno (${SALDO_FINAL}) diverge do saldo pré-compra (${SALDO_ANTES})!" >&2
  exit 1
fi
echo "[OK] Saldo recomposto após estorno: ${SALDO_FINAL} centavos (igual ao pré-compra)."
echo "== Demo concluída com sucesso =="
