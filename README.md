# Benefícios API

API REST de estudo para uma carteira de benefícios corporativos (`REFEICAO` e `ALIMENTACAO`), escrita em Java 17 e Spring Boot 4.0.10 com PostgreSQL, Flyway, Spring Security (JWT) e Testcontainers.

> **Resumo**
> - **Testes**: suíte automatizada (`./mvnw verify`) com PostgreSQL real (Testcontainers), sem H2.
> - **CI**: GitHub Actions com três jobs (`verify`, `compose-smoke`, `dependency-scan`).
> - **Concorrência**: com 500 centavos de saldo e 20 compras simultâneas de 100 centavos, o teste verifica 5 compras concluídas, 15 rejeitadas e saldo final zero.
> - **Livro-razão**: saldo é a soma de lançamentos em centavos; a tabela `lancamento` só recebe inserções (triggers bloqueiam `UPDATE`/`DELETE`/`TRUNCATE`).
> - **App iOS** que consome esta API (repositório separado): https://github.com/jotape12-Dev/beneficios-ios

> **A IA do projeto está NÃO APROVADA.** Esta API não tem IA. O assistente que a consulta, no [benefits-intelligence](https://github.com/jotape12-Dev/benefits-intelligence#resultado-do-test-v8-não-aprovado), foi reprovado no test-v8: reconheceu só 13 de 38 perguntas sobre saldo, a fidelidade financeira de C (a configuração com modelo) ficou em 58/62 e a abstenção em 21/30, e duas credenciais fictícias chegaram ao modelo local. A entrega está bloqueada em A, B e C, inclusive no modo por regras, sem modelo.

## Os três repositórios

| Repositório | Papel |
|---|---|
| [beneficios-api](https://github.com/jotape12-Dev/beneficios-api) | Java. Guarda o dinheiro: crédito, compra, confirmação, estorno e o registro de cada tentativa. Decide o que é aceito. |
| [beneficios-ios](https://github.com/jotape12-Dev/beneficios-ios) | App de colaborador, caixa e RH. Fala com o Java para operar e com o BI para perguntar. |
| [benefits-intelligence](https://github.com/jotape12-Dev/benefits-intelligence) | Assistente e painel `/ops`. O assistente lê o Java com o token do próprio titular e explica. O painel tem token próprio e mostra histórico sintético; só em `make demo-ciclo` entram contagens do Java por loja e hora (sem pessoa, carteira ou valor) e relatos escritos no app. Nenhum dos dois autoriza nem movimenta dinheiro. |

O [roteiro de demonstração](https://github.com/jotape12-Dev/benefits-intelligence/blob/main/docs/roteiro.md) usa os três juntos.

## O que é e o que NÃO é

- **O que é**: projeto de estudo e portfólio técnico focado em modelagem financeira em livro-razão (valores inteiros em centavos), controle de concorrência com bloqueio pessimista, idempotência com snapshot imutável, estorno único, autenticação/autorização por perfil com JWT, erros padronizados em `ProblemDetail` (RFC 9457), testes com PostgreSQL real e pipeline de CI (testes, smoke de Docker Compose e scan SCA).
- **O que NÃO é**: não é um sistema em uso real, não foi validado fora do ambiente local e do CI e não representa nenhuma empresa real. Todos os usuários, senhas, carteiras e segredos de exemplo são 100% fictícios. O escopo deste repositório é a API REST (sem Kafka, Redis ou microsserviços); o cliente mobile fica em outro repositório: [beneficios-ios](https://github.com/jotape12-Dev/beneficios-ios).

## Demonstração pública

Há uma instância de demonstração publicada pelo dono do projeto em **https://beneficios-api-production.up.railway.app**.

- Swagger UI: https://beneficios-api-production.up.railway.app/swagger-ui/index.html
- OpenAPI: https://beneficios-api-production.up.railway.app/v3/api-docs

**Aviso honesto:**
- É uma demonstração de estudo, com dados fictícios, e não um serviço em uso real.
- A instância pública foi atualizada em 25/12/2026, por deploy manual, para o commit `f185f8f` (migrações Flyway até a V10). Depois do deploy, foram verificados só `/health` e `/v3/api-docs`, que declara `Idempotency-Key` obrigatória no crédito. Nenhum crédito foi feito nela, então a repetição com a mesma chave e a recusa por teto não foram testadas nessa instância. Commits posteriores dependem de deploy manual.
- Os usuários e a senha (`password`) são públicos e estão listados na seção "Seed fictício" abaixo.
- Qualquer pessoa pode creditar, comprar e estornar; portanto os saldos podem estar alterados.
- Sem garantia de disponibilidade nem de preservação dos dados; sem SLA.
- Este README não afirma número de instâncias nem desempenho dessa instância.

Exemplo (login com o usuário fictício de RH):

```bash
curl -sS -X POST https://beneficios-api-production.up.railway.app/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"rh.demo@example.invalid","password":"password"}'
```

## Endpoints

A tabela resume as principais respostas de cada rota.

| Método | Rota | Perfil | Regra principal |
|---|---|---|---|
| `POST` | `/auth/login` | Público | Emite JWT HS256 de acesso (15 min por padrão, `app.jwt.access-ttl`) com `sub`, `perfil` e `uid`, mais `refreshToken`/`refreshExpiresAt` (7 dias, `app.jwt.refresh-ttl`) |
| `POST` | `/auth/refresh` | Público | Troca um refresh token válido por um par novo (rotação); corpo `{"refreshToken":"..."}` (`200`/`400`/`401`/`503`) |
| `POST` | `/auth/logout` | Público | Revoga a família do refresh (`204`, inclusive para token desconhecido). Corpo inválido (`400`) ou timeout de trava (`503`) |
| `GET` | `/health` | Público | `200` com `{"status":"UP"}` se a API alcança o banco; `503` sem detalhes se não alcança em 2 s |
| `POST` | `/carteiras/{id}/creditos` | `RH` | Exige `Idempotency-Key`. Credita valor positivo em centavos (`201`); `409` se a chave já foi usada com outra carteira ou outro valor; `422` acima de R$ 10.000,00 por crédito ou se o saldo passaria de R$ 100.000,00 (padrões configuráveis) |
| `GET` | `/carteiras/me/saldo` | `COLABORADOR` | Saldo calculado por carteira do `uid` autenticado (`200`) |
| `GET` | `/carteiras/me/extrato` | `COLABORADOR` | Extrato paginado (`criado_em DESC, id DESC`, `size <= 100`) (`200`) |
| `POST` | `/compras` | `ESTABELECIMENTO` | Exige `Idempotency-Key`. Compra concluída (`201`), pendente de OTP (`202`), conflito (`409`) ou rejeição (`422`) |
| `POST` | `/compras/{id}/confirmar` | `ESTABELECIMENTO` | Confirma compra pendente com `{"codigo":"000000"}`; OTP de 6 dígitos, uma utilização (`201`/`400`/`401`/`403`/`404`/`409`/`422`/`423`/`503`) |
| `GET` | `/carteiras/me/confirmacoes` | `COLABORADOR` | Lista até 20 pendentes não expiradas das próprias carteiras, com OTP derivado (`200`/`403`/`503`) |
| `POST` | `/compras/{id}/estorno` | `ESTABELECIMENTO` | Estorno total único pelo estabelecimento dono da compra (`201`/`409`); `422` se o saldo passaria do máximo suportado |
| `GET` | `/estabelecimentos/me/vendas` | `ESTABELECIMENTO` | Vendas concluídas do próprio estabelecimento, inclusive estornadas (`criado_em DESC, id DESC`, `page` a partir de 0, `size` 1..100). Não traz carteira nem colaborador (`200`/`400`/`401`/`403`) |
| `GET` | `/carteiras/me/tentativas` | `COLABORADOR` | Tentativas de compra do próprio titular (aprovadas, recusadas, pendentes, expiradas, esgotadas, estornadas); janela máx. 30 dias, `limit` 1..50, cursor opaco. Somente leitura (`200`/`400`/`401`/`403`/`503`) |
| `GET` | `/carteiras/me/tentativas/{attemptId}` | `COLABORADOR` | Detalhe com eventos sequenciados; mesmo `404` para tentativa ausente ou alheia; nunca expõe OTP (`200`/`401`/`403`/`404`/`503`) |
| `GET` | `/operacao/agregados?dia=AAAA-MM-DD` | Token de serviço | Contagens de tentativas por estabelecimento e hora fechada. Desligada por padrão: sem `OPERACAO_TOKEN`, responde `404` (`200`/`400`/`401`/`404`) |

### Refresh token rotativo (`/auth/refresh`, `/auth/logout`)

- O refresh token é opaco (256 bits aleatórios, `SecureRandom`) e só o **SHA-256** dele é guardado (`refresh_token.token_hash`); o valor devolvido ao cliente nunca é gravado nem logado.
- A cada uso o token é **rotacionado**: o antigo é revogado e um novo é emitido na mesma família (`familia_id`). A rotação é um `UPDATE ... WHERE revogado_em IS NULL AND expira_em > agora RETURNING ...` atômico.
- **Reuso detectado**: apresentar um token já revogado revoga todos os refresh tokens da família e responde `401`. A revogação é confirmada no banco mesmo com a resposta de erro (o resultado é devolvido como valor e só depois traduzido em `401`, fora da transação).
- Token expirado, inexistente, revogado ou reutilizado devolvem a **mesma** resposta (`401`, `Refresh token inválido ou expirado`), sem revelar se o token existe.
- **Colisão conservadora**: se duas requisições usam o mesmo refresh, a segunda detecta reuso e revoga até o refresh recém-emitido pela primeira. O access token da primeira continua válido até expirar. Serialize as renovações no cliente.
- Operações sobre uma família (rotação, reuso, logout) são serializadas por um `pg_advisory_xact_lock` da família, tomado antes de qualquer lock de linha.
- `/auth/logout` é idempotente. Com corpo válido, revoga a família se encontrada e responde `204`. Corpo ausente, `refreshToken` em branco ou com mais de 128 caracteres gera `400`. Se a espera pela trava da família exceder o `lock_timeout` (5 s), a operação retorna `503`.
- **TTL absoluto da família**: `app.jwt.refresh-absolute-ttl` (padrão 30 dias, deve ser ≥ `refresh-ttl`; validado no boot). A rotação nunca estende a validade além dele (`expira_em = min(agora + refresh-ttl, teto da família)`).
- A rotação relê o usuário no banco: usuário desabilitado/inexistente → `401` genérico e a família é revogada; `perfil` e `uid` do novo access vêm do banco, não do token antigo.
- `/auth/login`, `/auth/refresh` e `/auth/logout` ignoram um cabeçalho `Authorization: Bearer` expirado ou inválido.

## Como rodar em 3 comandos (Docker Compose)

Pré-requisito: Docker com o plugin **`docker compose`** (Compose v2). O `Dockerfile` é multi-stage (`eclipse-temurin:17-jdk` → `eclipse-temurin:17-jre`), dispensando Java ou Maven no host para subir via Compose.

```bash
cp .env.example .env
docker compose up -d --build --wait
./scripts/demo.sh
```

> **Alternativa para host sem o plugin `docker compose` (ex.: Colima sem plugin nativo)**: substitua o passo 2 pelo container oficial `docker:cli` apontando para o socket local:
> ```bash
> docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v "$PWD":"$PWD" -w "$PWD" docker:cli compose up -d --build --wait
> ```

- A API responde em `http://localhost:8080` e o Swagger UI em `http://localhost:8080/swagger-ui.html`.
- Para encerrar e remover containers e volumes: `docker compose down -v`.
- **Segredos**: `DB_PASSWORD`, `JWT_SECRET` e `COMPRA_OTP_KEY` são obrigatórios via ambiente ou `.env` (sem valores padrão no `docker-compose.yml`). Nunca versione `.env`.
- **Banco local com V8 antiga**: se o Flyway acusar divergência de checksum da V8, recrie o banco com `docker compose down -v` e depois `docker compose up -d --build --wait`. Isso apaga os dados locais do volume.

### Seed fictício do perfil `local`

O `docker-compose.yml` usa `SPRING_PROFILES_ACTIVE=local`, aplicando `db/local/R__seed_local_users.sql` com **5 usuários fictícios** (senha demonstrativa local: `password`):

- `rh.demo@example.invalid` — perfil `RH`
- `colaborador.demo@example.invalid` — perfil `COLABORADOR`
  - Carteira `REFEICAO`: `10000000-0000-0000-0000-000000000001`
  - Carteira `ALIMENTACAO`: `10000000-0000-0000-0000-000000000002`
- `colaborador.outro@example.invalid` — perfil `COLABORADOR` (sem carteiras no seed)
- `estabelecimento.demo@example.invalid` — perfil `ESTABELECIMENTO` (categoria `REFEICAO`)
- `estabelecimento.mercado@example.invalid` — perfil `ESTABELECIMENTO` (categoria `ALIMENTACAO`)

## Como rodar os testes

O repositório usa Maven Wrapper (`./mvnw`) com Java 17 e sobe PostgreSQL real via Testcontainers (exige Docker em execução):

```bash
./mvnw verify
```

> **Nota (macOS com Colima)**: se `/var/run/docker.sock` não existir no host, informe o socket do Colima e o override do Ryuk:
> ```bash
> DOCKER_HOST="unix://${HOME}/.colima/default/docker.sock" \
> TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE="/var/run/docker.sock" \
> ./mvnw verify
> ```

## Exemplos `curl`

Execute os passos na mesma sessão Bash, com Python 3 e o perfil `local`. O [scripts/demo.sh](scripts/demo.sh) automatiza login, crédito com repetição, saldo, extrato, compra direta, replay, conflito de chave, saldo insuficiente e estorno. Renovação, logout e OTP aparecem apenas nos exemplos manuais.

### 1. Login (`POST /auth/login`)

```bash
TOKEN_RH=$(curl -sS -X POST http://localhost:8080/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"rh.demo@example.invalid","password":"password"}' \
  | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["accessToken"])')

TOKEN_COLAB=$(curl -sS -X POST http://localhost:8080/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"colaborador.demo@example.invalid","password":"password"}' \
  | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["accessToken"])')

TOKEN_ESTAB=$(curl -sS -X POST http://localhost:8080/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"estabelecimento.demo@example.invalid","password":"password"}' \
  | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["accessToken"])')
```

### 1b. Renovar e encerrar (`POST /auth/refresh`, `POST /auth/logout`)

```bash
LOGIN=$(curl -sS -X POST http://localhost:8080/auth/login -H 'Content-Type: application/json' \
  -d '{"username":"colaborador.demo@example.invalid","password":"password"}')
REFRESH=$(echo "$LOGIN" | python3 -c 'import sys,json;print(json.load(sys.stdin)["refreshToken"])')

# Rotação: devolve um par novo (accessToken + refreshToken); o refresh antigo deixa de valer.
curl -sS -X POST http://localhost:8080/auth/refresh -H 'Content-Type: application/json' \
  -d "{\"refreshToken\":\"$REFRESH\"}"

# Reapresentar o refresh antigo = reuso: 401 e a família inteira é revogada.
curl -i -sS -X POST http://localhost:8080/auth/refresh -H 'Content-Type: application/json' \
  -d "{\"refreshToken\":\"$REFRESH\"}"

# Logout com o refresh já revogado: 204.
curl -i -sS -X POST http://localhost:8080/auth/logout -H 'Content-Type: application/json' \
  -d "{\"refreshToken\":\"$REFRESH\"}"
```

### 2. Crédito (`POST /carteiras/{id}/creditos`)

```bash
CHAVE_CREDITO=$(python3 -I -c 'import uuid; print(uuid.uuid4())')
curl -sS -X POST http://localhost:8080/carteiras/10000000-0000-0000-0000-000000000001/creditos \
  -H "Authorization: Bearer ${TOKEN_RH}" \
  -H "Idempotency-Key: ${CHAVE_CREDITO}" \
  -H 'Content-Type: application/json' \
  -d '{"valorCentavos":5000}'

# Se a resposta se perder, repita com a mesma chave: 201 com o mesmo lancamentoId, sem novo crédito.
curl -sS -X POST http://localhost:8080/carteiras/10000000-0000-0000-0000-000000000001/creditos \
  -H "Authorization: Bearer ${TOKEN_RH}" \
  -H "Idempotency-Key: ${CHAVE_CREDITO}" \
  -H 'Content-Type: application/json' \
  -d '{"valorCentavos":5000}'
```

### 3. Saldo e extrato (`GET /carteiras/me/saldo` e `GET /carteiras/me/extrato`)

```bash
curl -sS http://localhost:8080/carteiras/me/saldo \
  -H "Authorization: Bearer ${TOKEN_COLAB}"

curl -sS "http://localhost:8080/carteiras/me/extrato?page=0&size=20" \
  -H "Authorization: Bearer ${TOKEN_COLAB}"
```

### 4. Compra (`POST /compras`)

```bash
CHAVE_COMPRA=$(python3 -I -c 'import uuid; print(uuid.uuid4())')
COMPRA_ID=$(curl -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: ${CHAVE_COMPRA}" \
  -H 'Content-Type: application/json' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":2000}' \
  | tee /dev/stderr | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["lancamentoId"])')
```

### 5. Repetição idempotente (`201`, mesmo snapshot, sem novo débito)

```bash
curl -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: ${CHAVE_COMPRA}" \
  -H 'Content-Type: application/json' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":2000}'
```

### 6. Mesma `Idempotency-Key` com corpo diferente (`409 Conflict`)

```bash
curl -i -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: ${CHAVE_COMPRA}" \
  -H 'Content-Type: application/json' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":2500}'
```

### 7. Compra de valor alto e leitura da confirmação (`202 Accepted`)

Com o limite padrão de `20000` centavos, compras a partir desse valor exigem OTP. Após a compra de `2000`, restam `3000` centavos do crédito inicial. O RH acrescenta `20000` para cobrir a nova compra. O estabelecimento usa uma chave nova e recebe o ID e o vencimento da pendência, ainda sem débito.

```bash
curl -fsS -X POST http://localhost:8080/carteiras/10000000-0000-0000-0000-000000000001/creditos \
  -H "Authorization: Bearer ${TOKEN_RH}" \
  -H "Idempotency-Key: $(python3 -I -c 'import uuid; print(uuid.uuid4())')" \
  -H 'Content-Type: application/json' \
  -d '{"valorCentavos":20000}'

CHAVE_COMPRA_ALTA=$(python3 -I -c 'import uuid; print(uuid.uuid4())')
COMPRA_PENDENTE_ID=$(curl -fsS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H "Idempotency-Key: ${CHAVE_COMPRA_ALTA}" \
  -H 'Content-Type: application/json' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":20000}' \
  | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["compraPendenteId"])')

CODIGO=$(curl -fsS http://localhost:8080/carteiras/me/confirmacoes \
  -H "Authorization: Bearer ${TOKEN_COLAB}" \
  | python3 -I -c 'import json,sys; print(next(p["codigo"] for p in json.load(sys.stdin) if p["compraPendenteId"] == sys.argv[1]))' "$COMPRA_PENDENTE_ID")
```

### 8. Confirmação da compra (`201 Created`)

O estabelecimento envia o código consultado pelo colaborador antes de vencer o prazo padrão de cinco minutos.

```bash
curl -i -sS -X POST "http://localhost:8080/compras/${COMPRA_PENDENTE_ID}/confirmar" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H 'Content-Type: application/json' \
  -d "{\"codigo\":\"${CODIGO}\"}"
```

A confirmação registra um único débito e uma resposta imutável para replay da `Idempotency-Key` original. Cada código incorreto enviado pelo estabelecimento conta como tentativa e retorna `401`. Ao atingir o limite configurado (3 por padrão), a pendência se esgota e novas tentativas retornam `423`. Falta de saldo retorna `422` sem consumir tentativa. Compra expirada ou já utilizada retorna `409`.

### 9. Estorno (`201`) e segundo estorno (`409 Conflict`)

```bash
# Primeiro estorno -> 201 Created (saldo recomposto)
curl -i -sS -X POST "http://localhost:8080/compras/${COMPRA_ID}/estorno" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}"

# Segundo estorno da mesma compra -> 409 Conflict
curl -i -sS -X POST "http://localhost:8080/compras/${COMPRA_ID}/estorno" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}"
```

### 10. Tentativas de compra (`GET /carteiras/me/tentativas`)

O [Benefits Intelligence](https://github.com/jotape12-Dev/benefits-intelligence) consulta `GET /carteiras/me/tentativas` para localizar as tentativas de compra do titular e usar esse histórico no diagnóstico.

```bash
# Lista do titular autenticado (mais recentes primeiro). nextCursor != null => há próxima página.
curl -sS "http://localhost:8080/carteiras/me/tentativas?limit=20" \
  -H "Authorization: Bearer ${TOKEN_COLAB}"

# Detalhe com eventos (ex.: PENDING_CREATED -> CONFIRMATION_FAILED -> CONFIRMED -> REVERSED)
curl -sS "http://localhost:8080/carteiras/me/tentativas/${ATTEMPT_ID}" \
  -H "Authorization: Bearer ${TOKEN_COLAB}"
```

Contrato: `src/test/resources/contracts/java-attempts.openapi.yaml` (cópia do contrato aprovado; `AttemptContractTest` valida respostas reais contra ele e compara com o `/v3/api-docs`). Estados: `APPROVED`, `DECLINED` (`INSUFFICIENT_FUNDS`, `CATEGORY_MISMATCH`, `PENDING_LIMIT_REACHED`), `PENDING_CONFIRMATION`, `EXPIRED`, `EXHAUSTED`, `REVERSED`. O `status` de um **evento** pode diferir do status atual da **tentativa** (ex.: confirmação sem saldo gera evento `CONFIRMATION_DECLINED`/`DECLINED`, e a tentativa segue `PENDING_CONFIRMATION`).

### 11. Vendas do estabelecimento (`GET /estabelecimentos/me/vendas`)

```bash
curl -sS "http://localhost:8080/estabelecimentos/me/vendas?page=0&size=20" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}"
```

O estabelecimento vem só do token. Use o `lancamentoId` de cada venda em `POST /compras/{id}/estorno`. Quando `estornada` é `true`, `estornadaEm` traz o horário. Compras pendentes e recusadas não aparecem.

## Decisões

### Evidência de tentativas (V9)

- **Recusa não é lançamento**: `tentativa_compra` (projeção) e `tentativa_evento` (só inserção) ficam fora do livro-razão; saldo continua vindo apenas de `lancamento`.
- **Recusa sem rollback**: categoria, saldo e teto de pendentes viram `PurchaseOutcome.Declined` dentro da transação; a evidência é confirmada sem débito e a fachada `PurchaseService` lança o **mesmo** `422`/`409` de antes, depois do commit.
- **Estrito x melhor esforço**: aprovação, pendência, confirmação e estorno gravam evidência na mesma transação (falha = operação falha, sem débito). Recusas e eventos de auditoria do OTP usam `SAVEPOINT`: em falha, a evidência é descartada, o resultado de domínio segue igual e o contador `attempt_evidence_unavailable` sobe (sem evento falso).
- **Replay**: `201`/`202` repetidos não criam tentativa; cada avaliação `422` cria uma tentativa nova (a recusa continua não consumindo a `Idempotency-Key`).
- **Expiração projetada**: a leitura não grava `EXPIRADA`; aplica a regra `expira_em <= agora` com o `Clock` injetado e marca `statusSource = PROJECTED_EXPIRY`.

### Agregados de operação (`GET /operacao/agregados`)

Contagens para o painel do `benefits-intelligence`, sem pessoa, carteira, tentativa ou valor.

- **Acesso**: cabeçalho `X-Operacao-Token`, comparado em tempo constante com `OPERACAO_TOKEN` (mínimo de 32 bytes; menor impede o boot). Sem a variável, a rota responde `404`. JWT de usuário não dá acesso.
- **O que conta**: cada tentativa conta uma vez, na hora em que foi decidida, com o resultado que tinha no fim daquela hora. O dia é o civil de `America/Sao_Paulo`.

| Situação | Campo |
|---|---|
| Aprovada na hora, ou pendente confirmada antes do fim da mesma hora | `approvals` |
| Recusa por saldo na criação | `personalDeclines` |
| Recusa por categoria | `categoryDeclines` |
| Pendente, expirada, esgotada ou confirmada só depois da hora | `pendingOrExpiredCount` |
| Recusa por teto de pendentes | `unknownCauses` |
| Estorno | Não conta; a compra segue em `approvals` |
| Repetição idempotente (`201`/`202`), código errado, `400`, `409` e `503` | Não contam |

- **Janela fechada não muda** (salvo gravação atrasada além da folga; ver "Limites conhecidos"): confirmação, expiração ou estorno posterior não altera uma hora já publicada; se alterasse, comparar duas consultas revelaria o evento. A hora só aparece 1 minuto depois do fim, por causa de gravações em andamento.
- **Supressão**: hora com 1 a 4 eventos sai com contagens nulas e `suppressedBelowMinDisclosure = true`. Hora sem eventos sai com zeros. Não há total do dia nem intervalo livre, que permitiriam descobrir a hora suprimida por subtração.
- **Não medido**: o Java não observa falha técnica. `confirmedTechnicalFailures` e `operationalEligibleAttempts` vão sempre nulos e listados em `notMeasured`, nunca como zero.
- **`dataCoverageRatio`**: fração da hora já decorrida, `1.0` em hora fechada. Não mede evidência perdida.
- **Hora em curso**: só com `OPERACAO_INCLUIR_HORA_EM_CURSO=true`, marcada com `partial = true`. Use apenas em demonstração local: consultas repetidas revelam cada evento novo.

### Decisões: o porquê

- **Livro-razão em vez de saldo mutável**: o saldo é a soma dos lançamentos, e o histórico nunca é reescrito. Uma coluna `saldo` atualizada in loco seria mais simples de ler, mas perderia a trilha de auditoria e abriria espaço para divergência entre saldo e movimentos.
- **Centavos inteiros em vez de decimais**: `BIGINT`/`long` não têm erro de arredondamento e a soma é exata. `double`/`float` acumulam erro, e `NUMERIC`/`BigDecimal` exigiriam política de escala em toda a API sem ganho para valores que já são múltiplos de 1 centavo.
- **Bloqueio pessimista (`SELECT ... FOR UPDATE`)**: a trava serializa as compras novas na mesma carteira e permite revalidar o saldo antes do débito, sem garantir a ordem de atendimento. Se a espera exceder o `lock_timeout`, a API responde `503`.
- **Idempotência com snapshot**: gravar o recibo da compra concluída permite recuperar a resposta original após uma falha de comunicação, mesmo se o saldo já tiver mudado.
- **Refresh token rotativo em vez de JWT longo**: o access token vale poucos minutos e o refresh é opaco, guardado só como SHA-256 e trocado a cada uso. Reapresentar um refresh já usado revoga a família inteira, o que limita o dano de um vazamento. Neste projeto, a validação do JWT dispensa consulta a uma lista de revogação.
- **OTP derivado por HMAC e de uso único em vez de armazenado**: o código de 6 dígitos é calculado por HMAC-SHA256 (chave `app.compra.otp-key`) sobre os dados da compra pendente (rederivado a partir dos valores lidos do banco) e recalculado na confirmação, em vez de ser guardado. A chave é distinta do segredo do JWT. Um hash unidirecional impediria exibir o código ao colaborador, e guardar o código em claro deixaria um segredo reversível no banco. Esse mecanismo **substitui o SMS** que existiria num fluxo real, e é uma simplificação de estudo, não um desenho recomendado para uso real.

### Por que livro-razão (ledger) e centavos (`long`)

- Valores monetários são sempre inteiros em centavos (`BIGINT` no PostgreSQL, `long` em Java), nunca `double`/`float`, com validação `@Positive` na API e `CHECK (valor_centavos > 0)` no banco.
- O saldo não existe como coluna mutável: é sempre a soma dos lançamentos (`CREDITO` + `ESTORNO` − `DEBITO`), convertida de `NUMERIC` (`SUM(BIGINT)`) para `long` exato via `BalanceAmounts.exactLong` (sem truncamento silencioso).
- **Tetos do crédito**: cada crédito pode ter até `1000000` centavos (R$ 10.000,00) e não pode deixar a carteira acima de `10000000` centavos (R$ 100.000,00). Os valores exatos passam. A recusa é `422`, com o limite em `detail` e sem lançamento, e a soma é feita com a carteira travada. Configure com `CREDITO_LIMITE_CENTAVOS` e `CREDITO_SALDO_LIMITE_CENTAVOS`; valor zero ou negativo impede o boot. Os tetos não valem para estorno, que pode deixar a carteira acima de R$ 100.000,00. Uma carteira acima do teto recusa novos créditos, mas aceita compras e estornos.
- **Saldo máximo do tipo numérico**: `9223372036854775807` centavos por carteira, o maior `long`. Com a carteira travada, crédito e estorno somam o saldo antes de lançar e recusam com `422`, sem lançamento, o que passaria desse valor.
- O extrato ordena deterministicamente por `(criado_em DESC, id DESC)` com `size` máximo de `100` e inclui `lancamentoEstornadoId` nos estornos.
- Triggers append-only em `lancamento` (`V2` `lancamento_append_only` para `UPDATE`/`DELETE` e `V3` `lancamento_no_truncate` para `TRUNCATE`) em `compra_idempotencia` (`V4`) e em `credito_idempotencia` (`V10`) bloqueiam mutações diretas no banco (não impedem DDL administrativo de dono/superusuário).

### Concorrência, ordem de locks e defesa em profundidade

- **Bloqueio pessimista na carteira**: crédito (`WalletService`), criação e confirmação de compra e estorno (`ReversalTransactionService`) executam `SELECT ... FROM carteira WHERE id = ? FOR UPDATE` via `JdbcTemplate` (SQL literal, sem cache L1).
- **Lock transacional de idempotência**: a compra adquire `pg_advisory_xact_lock(hash64(estabelecimento_id, idempotency_key))` antes de consultar `compra_idempotencia`. O crédito faz o mesmo com `hash64("credito", rh_id, idempotency_key)` e `credito_idempotencia`.
- **Timeout configurável (`app.wallet.lock-timeout`)**: padrão **`5s`** (configurável por propriedade; `SET LOCAL lock_timeout`), convertendo `SQLState 55P03` em `503 Service Unavailable` (`ProblemDetail`).
- **Ordem das travas**: uma compra nova segue `advisory → carteira` e a confirmação segue `advisory → compra_pendente → carteira`. O crédito segue `advisory → carteira` e o estorno trava só a carteira. Essa ordem reduz o risco de deadlock nesses fluxos.
- **Estorno e índice único parcial (`V6__unique_purchase_reversal.sql`)**: a ordem de validação no estorno é fixa (`404` compra inexistente → `422` tipo `!= DEBITO` → `403` dono diferente, incluindo `uid` sem vínculo de estabelecimento → `FOR UPDATE` na carteira → reconsulta `409` → saldo máximo `422` → `INSERT ESTORNO`). Como defesa em profundidade, `uq_lancamento_estornado_id` (`UNIQUE (lancamento_estornado_id) WHERE lancamento_estornado_id IS NOT NULL`) garante unicidade no banco; `ReversalService` intercepta `PSQLException` com `SQLState 23505` e constraint exata `uq_lancamento_estornado_id` fora da transação abortada e converte em `409` (relançando outras constraints ou `23503`).

### Idempotência

- Cabeçalho `Idempotency-Key` obrigatório em `POST /compras` e em `POST /carteiras/{id}/creditos` (1 a 128 caracteres não brancos; fora disso, `400 ProblemDetail`).
- O hash da requisição é `SHA-256` da string canônica tipada `carteiraId=<id>|valorCentavos=<long>`. A ordem dos campos e os espaços no JSON não alteram o hash. Para o mesmo estabelecimento e chave, outro conteúdo gera `409`.
- Com o mesmo conteúdo, o replay de `POST /compras` consulta a chave sob a trava de idempotência, sem travar a carteira nem reavaliar categoria, saldo ou limite de OTP. Retorna `202` com o mesmo ID e vencimento enquanto a compra está pendente, `409` se venceu ou esgotou as tentativas e `201` se foi concluída.
- A resposta `201` original é gravada como snapshot imutável em `compra_idempotencia` (com FK para `lancamento` restaurada em `V5`), nunca modificada pelo estorno: um replay tardio após estorno devolve o snapshot original sem novo débito.
- **Crédito (`V10`)**: a chave vale por usuário de RH e usa o mesmo hash. A repetição devolve o `201` original, gravado em `credito_idempotencia` na mesma transação do lançamento, sem reavaliar carteira, tetos ou saldo. Outra carteira ou outro valor gera `409`.
- Recusas (`400`, `404`, `422`) e `503` não gravam a chave do crédito: a mesma chave pode ser reenviada e será avaliada de novo.

### Autenticação JWT e `ProblemDetail` (RFC 9457)

- `JWT_SECRET` é obrigatório no boot (fail-fast, sem default, não branco, mínimo 32 bytes UTF-8); `NimbusJwtDecoder` fixa `MacAlgorithm.HS256`, exige `exp`, `iat`, `iss = beneficios-api`, `perfil` válido e `uid` UUID, com `clockSkew = 0`.
- `JwtAuthenticationConverter` mapeia `perfil` → `ROLE_<perfil>`; a identidade do colaborador/estabelecimento vem sempre do claim `uid`, nunca do corpo.
- Os erros HTTP tratados pela API (`400`, `401`, `403`, `404`, `405`, `409`, `415`, `422`, `423`, `503`) retornam `application/problem+json;charset=UTF-8` com `detail` sanitizado (`ApiExceptionHandler` + `AuthenticationEntryPoint`/`AccessDeniedHandler`).

### Spring Boot `4.0.10` e overrides de dependências

- O projeto usa **Spring Boot `4.0.10`** (`tomcat 11.0.27`, `spring-framework 7.0.11`, `jackson 3.1.8/2.21.8`, `spring-security 7.0.9`, `logback 1.5.38`, `log4j-api 2.25.5`) e mantém dois overrides em `pom.xml`: `postgresql.version=42.7.15` (BOM traz `42.7.14`) e `hibernate.version=7.2.26.Final` (BOM traz `7.2.25.Final`).

## Limites conhecidos (lista honesta)

- **Idempotência sem TTL**: chaves gravadas em `compra_idempotencia` e `credito_idempotencia` não expiram nem possuem rotina de expurgo.
- **A chave do crédito é obrigatória desde a `V10`**: clientes que não a enviam recebem `400` e não conseguem creditar. O app e os scripts que creditam precisam ser atualizados junto com a API.
- **A proteção do crédito depende do cliente**: a API reconhece a repetição pela chave. Duas requisições iguais com chaves diferentes, ou de dois usuários de RH, são dois créditos, e crédito não tem estorno. Créditos em dobro anteriores à `V10` não são detectados nem corrigidos.
- **Carteira que já passou do saldo máximo do tipo numérico**: se a soma ultrapassou o limite antes desta verificação existir, a carteira não se recupera pela API. O saldo do colaborador (todas as suas carteiras) e novas compras nela respondem `500`; crédito e estorno respondem `422`; o extrato continua legível. Os lançamentos são append-only, então o reparo é manual.
- **Estorno no saldo máximo do tipo numérico**: um estorno que passaria de `9223372036854775807` centavos é recusado com `422`; depois de um novo débito, ele pode ser repetido. O teto comercial de R$ 100.000,00 não bloqueia estorno.
- **Access token em voo não é revogado**: o logout e a revogação da família de refresh não invalidam um access token já emitido, que segue válido até expirar. HS256 simétrico foi adotado por ser monolito de estudo com emissor e verificador únicos.
- **OTP exibido ao colaborador pela API substitui o SMS**: o código é derivado por HMAC e lido em `GET /carteiras/me/confirmacoes`; num fluxo real ele iria por um canal separado. Desenho de estudo.
- **Pendentes expiram por consulta, sem job**: compras pendentes são marcadas como expiradas ao listar ou confirmar; não há tarefa agendada.
- **`refresh_token` cresce sem purga**: não há job de limpeza, e cada login cria uma família nova.
- **Teto de pendentes**: a API conta as compras ainda sem confirmação criadas na janela definida por `app.compra.otp-ttl` (5 minutos por padrão). O teto é de 2 por estabelecimento na mesma carteira e 5 no total por carteira. Ao atingir qualquer teto, novas pendências nesse grupo recebem `409`.
- **Teto de pendentes disputa a trava da carteira**: criar uma pendente (`POST /compras` com valor `>=` limite) trava a carteira para contar o teto e compete com compras e créditos legítimos; com `lock_timeout` de 5 s, a espera excedida vira `503`.
- **O teto limita, mas não elimina, o palpite do OTP**: estimativa com os valores padrão (hipótese, não medida) de cerca de 5 pendentes por 5 minutos por carteira, com 3 tentativas cada: 15 palpites contra 10^6 códigos, ~1,5e-5 por janela. Sob ataque contínuo, algo da ordem de 0,4% ao dia por carteira-alvo, e só com estabelecimentos cooperando (o teto por estabelecimento é 2).
- **Tentativas esgotadas**: o estabelecimento envia o código para confirmação. O limite padrão é de 3 erros por pendência (`app.compra.otp-max-tentativas`, configurável de 1 a 3). Uma pendência esgotada ocupa uma vaga somente até o fim da janela contada desde sua criação. O último erro não reinicia o prazo. O campo `detail` distingue o `409` do teto daquele de uma pendência expirada.
- **Chave do OTP distinta e rotação**: `app.compra.otp-key` precisa ser diferente de `JWT_SECRET` (o boot recusa chaves iguais) e ter ao menos 32 bytes. Após a troca da chave, a listagem e a confirmação recalculam o OTP com a nova chave. Consulte a listagem novamente antes de confirmar a compra, pois o código anterior pode ter mudado. A troca preserva a pendência e seu prazo de validade. Uma instância pública, num novo deploy, precisa de chave própria; os valores de `.env.example`, Compose e CI são apenas exemplos.
- **Mudança de `otp-limite-centavos`**: o novo limite só se aplica à criação de compras com chaves ainda livres.
- **Código de confirmação errado responde `401`**: é o mesmo status de sessão inválida. O app iOS reconhece o código errado pelo campo `detail`; qualquer outro `401` na confirmação mantém a pendência e a sessão e pede nova digitação, sem reenvio automático.
- **Ramo `23505 -> 409` do estorno**: testado de forma automatizada por injeção/mock unitário em `ReversalServiceTest` (não por corrida real com a reconsulta ativa).
- **Ordem `404 -> 422 -> 403` no estorno (risco residual aceito)**: como a existência e o tipo do lançamento são verificados antes da autoria, um `ESTABELECIMENTO` autenticado pode inferir a existência e o tipo (compra ou crédito/estorno) de um ID de lançamento que não lhe pertence. Decisão consciente sem exposição de saldo, cliente ou valor; mitigação possível seria devolver `404` uniforme para lançamento alheio.
- **Testes de crédito concorrente**: verificam a conclusão das operações e a soma dos lançamentos nos cenários exercitados. Os testes com `FOR SHARE` e leitura pós-lock verificam o bloqueio da carteira.
- **Scan SCA (`dependency-scan`)**: reprova com vulnerabilidade `CRITICAL` que tenha correção; as demais só aparecem no resumo. Se o Trivy falhar ou não analisar nenhum pacote, o job reprova no push da `main` e só avisa em PR. A `main` não tem proteção de branch, então um job reprovado não impede o merge. O scan usa um único scanner (Trivy) e cobre apenas bibliotecas Java em `/app/app.jar` (`vuln-type: library`, `Type == jar`), sem auditar pacotes de SO da imagem base Ubuntu (`eclipse-temurin:17-jre`).
- **Tentativas anteriores à V9 não existem**: compras e estornos antigos não ganham tentativa; o histórico não é reconstruído.
- **Tentativa iniciada pelo estabelecimento**: quem informa a `carteiraId` é o estabelecimento; um estabelecimento que conheça o UUID de uma carteira pode gerar recusas no histórico do titular. Mitigação atual: só grava se a carteira existir; não há notificação nem teto por carteira.
- **Repetição de transporte de um `422` vira duas tentativas**: o Java não distingue reenvio de nova tentativa legítima com a mesma chave.
- **Agregados protegem eventos, não pessoas**: o mínimo de 5 conta tentativas, então cinco tentativas da mesma pessoa publicam a hora. Numa hora publicada, uma contagem isolada pode ser 1. A própria supressão revela que houve de 1 a 4 eventos.
- **Supressão contornável por quem cria tentativas**: quem tem o token de serviço e também gera tentativas na loja pode somar 5 próprias na mesma hora, fazer a janela ser publicada e subtraí-las para obter as 1 a 4 alheias.
- **A folga de 1 minuto é heurística**: uma transação que decidiu dentro da hora e só confirmou no banco depois da folga mudaria uma hora já publicada. O caso não foi reproduzido.
- **Agregados podem subestimar recusas**: a evidência de recusa é gravada em melhor esforço, e a resposta não indica o que se perdeu. Horas anteriores à V9 aparecem com zeros, embora não tenham sido observadas.
- **Agregados sem índice por data**: a consulta percorre `tentativa_compra`; o custo com muitas tentativas não foi medido.
- **Sem nome de loja**: tentativas expõem só `merchantId` (UUID) e a categoria aceita.
- **`attempt_evidence_unavailable` sem exportador**: contador em memória + log `WARN` (o projeto não tem actuator/micrometer).
- **Histórico de vendas por página numerada**: vendas novas entre duas leituras deslocam as páginas, e as últimas linhas de uma podem se repetir na seguinte; o cliente deve descartar `lancamentoId` repetido e recarregar da página 0 para ver vendas novas. A listagem omite a `carteiraId` de propósito: o estorno não precisa dela, e quem a conhece pode gerar recusas no histórico do titular.
- **Estorno total apenas**: não há estorno parcial nem cancelamento por outros perfis.
- **Sem rate limit**: nenhum controle de taxa por IP ou usuário, inclusive em login, refresh e confirmação de OTP (o limite de tentativas vale por compra pendente).
- **Seed e credenciais demonstrativas**: a senha local `password` existe apenas no perfil `local` (`R__seed_local_users.sql` e `scripts/demo.sh`), exclusivamente com dados fictícios.
- **Swagger UI / OpenAPI públicos e imagens sem digest**: `/v3/api-docs/**` e `/swagger-ui/**` são `permitAll()` em qualquer perfil, e as imagens base Docker usam tags móveis sem `@sha256`.
- **`/health` é público e consulta o banco**: chamadas simultâneas dividem uma única consulta, então a rota ocupa no máximo uma conexão. Se o pool estiver esgotado por mais de 2 s, a resposta também é `503`. O healthcheck do Compose e do `Dockerfile` usa esta rota; `/v3/api-docs` continua público porque o Benefits Intelligence o usa como sinal de prontidão.
- **Verificação restrita a ambiente local e CI**: escopo da API REST monolítica com PostgreSQL; o app iOS é mantido em outro repositório e não é coberto pelos testes deste.

## CI (GitHub Actions)

O workflow [.github/workflows/ci.yml](.github/workflows/ci.yml) executa três jobs em `ubuntu-latest` (todas as actions fixadas por commit SHA):

- `verify`: valida Docker (`docker info`), `docker compose config --quiet` e executa `./mvnw --batch-mode --no-transfer-progress verify` com Java 17.
- `compose-smoke`: sobe PostgreSQL e API com `docker compose up -d --build --wait` (variáveis fictícias), valida `GET /v3/api-docs` (`200`) e `POST /auth/login` com o seed local e derruba com `docker compose down -v`.
- `dependency-scan`: constrói a imagem Docker e executa Trivy (`image` / `vuln-type: library`), publica a tabela de vulnerabilidades Java no Job Summary e reprova com `CRITICAL` corrigível. A regra fica em `.github/scripts/sca_gate.py` e tem testes com dados sintéticos.

## Licença

[MIT](LICENSE). Projeto de estudo com dados fictícios, sem garantia.
