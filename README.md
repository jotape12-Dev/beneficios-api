# Benefícios API

API REST de estudo para uma carteira de benefícios corporativos (`REFEICAO` e `ALIMENTACAO`), escrita em Java 17 e Spring Boot 4.0.10 com PostgreSQL, Flyway, Spring Security (JWT) e Testcontainers.

> **Resumo**
> - **Testes**: 115 testes automatizados (`./mvnw verify`, 0 falhas) com PostgreSQL real (Testcontainers), sem H2.
> - **CI**: GitHub Actions com três jobs (`verify`, `compose-smoke`, `dependency-scan`).
> - **Concorrência**: um teste dispara 20 compras simultâneas contra saldo para apenas 5; o resultado esperado é exatamente 5 sucessos e saldo nunca negativo.
> - **Livro-razão**: saldo é a soma de lançamentos em centavos; a tabela `lancamento` só recebe inserções (triggers bloqueiam `UPDATE`/`DELETE`/`TRUNCATE`).
> - **App iOS** que consome esta API (repositório separado): https://github.com/jotape12-Dev/beneficios-ios

## O que é e o que NÃO é

- **O que é**: projeto de estudo e portfólio técnico focado em modelagem financeira em livro-razão (valores inteiros em centavos), controle de concorrência com bloqueio pessimista, idempotência com snapshot imutável, estorno único, autenticação/autorização por perfil com JWT, erros padronizados em `ProblemDetail` (RFC 9457), testes com PostgreSQL real e pipeline de CI (testes, smoke de Docker Compose e scan SCA informativo).
- **O que NÃO é**: não é um sistema em uso real, não foi validado fora do ambiente local e do CI e não representa nenhuma empresa real. Todos os usuários, senhas, carteiras e segredos de exemplo são 100% fictícios. O escopo deste repositório é a API REST (sem Kafka, Redis ou microsserviços); o cliente mobile fica em outro repositório: [beneficios-ios](https://github.com/jotape12-Dev/beneficios-ios).

## Demonstração pública

Há uma instância de demonstração publicada pelo dono do projeto em **https://beneficios-api-production.up.railway.app**.

- Swagger UI: https://beneficios-api-production.up.railway.app/swagger-ui/index.html
- OpenAPI: https://beneficios-api-production.up.railway.app/v3/api-docs

**Aviso honesto:**
- É uma demonstração de estudo, com dados fictícios, e não um serviço em uso real.
- A instância pública pode estar numa versão anterior deste código (por exemplo, sem refresh token nem confirmação por OTP) até o dono do projeto decidir um novo deploy; este README não afirma qual versão está no ar.
- Os usuários e a senha (`password`) são públicos e estão listados na seção "Seed fictício" abaixo.
- Qualquer pessoa pode creditar, comprar e estornar; portanto os saldos podem estar alterados.
- Sem garantia de disponibilidade nem de preservação dos dados; sem SLA.
- Este README não afirma versão implantada, número de instâncias nem desempenho dessa instância.

Exemplo (login com o usuário fictício de RH):

```bash
curl -sS -X POST https://beneficios-api-production.up.railway.app/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"rh.demo@example.invalid","password":"password"}'
```

## Endpoints

| Método | Rota | Perfil | Regra principal |
|---|---|---|---|
| `POST` | `/auth/login` | Público | Emite JWT HS256 de acesso (15 min, `app.jwt.access-ttl`) com `sub`, `perfil` e `uid`, mais `refreshToken`/`refreshExpiresAt` (7 dias, `app.jwt.refresh-ttl`) |
| `POST` | `/auth/refresh` | Público | Troca um refresh token válido por um par novo (rotação); corpo `{"refreshToken":"..."}` (`200`/`401`) |
| `POST` | `/auth/logout` | Público | Revoga a família do refresh informado; sempre `204`, inclusive para token desconhecido |
| `POST` | `/carteiras/{id}/creditos` | `RH` | Credita valor positivo em centavos (`201`) |
| `GET` | `/carteiras/me/saldo` | `COLABORADOR` | Saldo calculado por carteira do `uid` autenticado (`200`) |
| `GET` | `/carteiras/me/extrato` | `COLABORADOR` | Extrato paginado (`criado_em DESC, id DESC`, `size <= 100`) (`200`) |
| `POST` | `/compras` | `ESTABELECIMENTO` | Cabeçalho `Idempotency-Key` obrigatório; valida categoria e saldo (`201`/`409`/`422`) |
| `POST` | `/compras/{id}/confirmar` | `ESTABELECIMENTO` | Confirma compra pendente com `{"codigo":"000000"}`; OTP de 6 dígitos, uma utilização (`201`/`401`/`409`/`422`/`423`) |
| `GET` | `/carteiras/me/confirmacoes` | `COLABORADOR` | Lista até 20 pendentes não expiradas das próprias carteiras, com OTP derivado (`200`) |
| `POST` | `/compras/{id}/estorno` | `ESTABELECIMENTO` | Estorno total único pelo estabelecimento dono da compra (`201`/`409`) |

### Refresh token rotativo (`/auth/refresh`, `/auth/logout`)

- O refresh token é opaco (256 bits aleatórios, `SecureRandom`) e só o **SHA-256** dele é guardado (`refresh_token.token_hash`); o valor devolvido ao cliente nunca é gravado nem logado.
- A cada uso o token é **rotacionado**: o antigo é revogado e um novo é emitido na mesma família (`familia_id`). A rotação é um `UPDATE ... WHERE revogado_em IS NULL AND expira_em > agora RETURNING ...` atômico.
- **Reuso detectado**: apresentar um token já revogado revoga a família inteira (inclusive o par novo) e responde `401`. A revogação é confirmada no banco mesmo com a resposta de erro (o resultado é devolvido como valor e só depois traduzido em `401`, fora da transação).
- Token expirado, inexistente, revogado ou reutilizado devolvem a **mesma** resposta (`401`, `Refresh token inválido ou expirado`), sem revelar se o token existe.
- **Colisão conservadora (consequência aceita):** se duas requisições concorrentes usam o mesmo refresh, uma vence e a outra é tratada como reuso, revogando a família, inclusive o par novo da vencedora. O cliente deve serializar as renovações.
- Operações sobre uma família (rotação, reuso, logout) são serializadas por um `pg_advisory_xact_lock` da família, tomado antes de qualquer lock de linha; assim, logout ou reuso concorrentes com uma rotação não deixam um par ativo. Com `lock_timeout` (5 s) estourado, a resposta é `503`.
- `/auth/logout` revoga a família do refresh informado e responde `204` sempre (idempotente). Corpo ausente, em branco ou `refreshToken` com mais de 128 caracteres segue a validação do projeto (`400` em `ProblemDetail`).
- **O access token em voo continua válido até expirar** (15 min); não há revogação de access token. O app iOS atual **não renova**: volta ao login a cada 15 min até a Fase 3 do app.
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
- **Segredos**: `DB_PASSWORD` e `JWT_SECRET` são obrigatórios via ambiente ou `.env` (sem valores padrão no `docker-compose.yml`). Nunca versione `.env`.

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

## Exemplos `curl` (fluxo testado ponta a ponta)

O mesmo fluxo está automatizado em [scripts/demo.sh](scripts/demo.sh).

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

# Logout: sempre 204 (idempotente).
curl -i -sS -X POST http://localhost:8080/auth/logout -H 'Content-Type: application/json' \
  -d "{\"refreshToken\":\"$REFRESH\"}"
```

### 2. Crédito (`POST /carteiras/{id}/creditos`)

```bash
curl -sS -X POST http://localhost:8080/carteiras/10000000-0000-0000-0000-000000000001/creditos \
  -H "Authorization: Bearer ${TOKEN_RH}" \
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
COMPRA_ID=$(curl -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H 'Idempotency-Key: compra-demo-0001' \
  -H 'Content-Type: application/json' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":2000}' \
  | tee /dev/stderr | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["lancamentoId"])')
```

### 5. Repetição idempotente (`201`, mesmo snapshot, sem novo débito)

```bash
curl -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H 'Idempotency-Key: compra-demo-0001' \
  -H 'Content-Type: application/json' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":2000}'
```

### 6. Mesma `Idempotency-Key` com corpo diferente (`409 Conflict`)

```bash
curl -i -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H 'Idempotency-Key: compra-demo-0001' \
  -H 'Content-Type: application/json' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":2500}'
```

### 7. Compra de valor alto e leitura da confirmação (`202 Accepted`)

Valores iguais ou acima de `app.compra.otp-limite-centavos` (padrão `20000`, em centavos) não debitam a carteira no POST. A resposta contém `compraPendenteId` e `expiraEm`; o colaborador autenticado busca o código de seis dígitos em suas confirmações:

```bash
curl -sS http://localhost:8080/carteiras/me/confirmacoes \
  -H "Authorization: Bearer ${TOKEN_COLAB}"
```

### 8. Confirmação da compra (`201 Created`)

Use o `codigo` retornado acima e o `compraPendenteId` da resposta `202`:

```bash
curl -i -sS -X POST "http://localhost:8080/compras/${COMPRA_PENDENTE_ID}/confirmar" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H 'Content-Type: application/json' \
  -d '{"codigo":"000000"}'
```

O exemplo usa `000000` apenas como formato; envie o valor efetivamente retornado pela API. A confirmação registra um único débito e uma resposta imutável para replay da `Idempotency-Key` original. Código incorreto retorna `401` e persiste a tentativa; a terceira tentativa incorreta esgota aquela pendência (`423` em chamadas seguintes). Falta de saldo retorna `422` sem consumir tentativa. Compra expirada ou já utilizada retorna `409`.

### 9. Estorno (`201`) e segundo estorno (`409 Conflict`)

```bash
# Primeiro estorno -> 201 Created (saldo recomposto)
curl -i -sS -X POST "http://localhost:8080/compras/${COMPRA_ID}/estorno" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}"

# Segundo estorno da mesma compra -> 409 Conflict
curl -i -sS -X POST "http://localhost:8080/compras/${COMPRA_ID}/estorno" \
  -H "Authorization: Bearer ${TOKEN_ESTAB}"
```

## Decisões

### Decisões: o porquê

- **Livro-razão em vez de saldo mutável**: o saldo é a soma dos lançamentos, e o histórico nunca é reescrito. Uma coluna `saldo` atualizada in loco seria mais simples de ler, mas perderia a trilha de auditoria e abriria espaço para divergência entre saldo e movimentos.
- **Centavos inteiros em vez de decimais**: `BIGINT`/`long` não têm erro de arredondamento e a soma é exata. `double`/`float` acumulam erro, e `NUMERIC`/`BigDecimal` exigiriam política de escala em toda a API sem ganho para valores que já são múltiplos de 1 centavo.
- **Lock pessimista (`SELECT ... FOR UPDATE`) em vez de otimista**: numa carteira disputada por compras simultâneas, o lock otimista (coluna de versão) faria as transações perdedoras falharem e repetirem, e o saldo só seria conferido no commit. Com o lock pessimista as operações se enfileiram, o saldo é revalidado dentro do lock e o resultado é determinístico; o custo é espera, limitada por `lock_timeout` (`503` se estourar).
- **Idempotência com snapshot em vez de apenas deduplicar**: ao repetir a mesma `Idempotency-Key` com o mesmo corpo, o cliente recebe a resposta `201` original, gravada e imutável, e não um erro. Assim um retry após timeout é seguro, e a mesma chave com corpo diferente é `409`, nunca uma segunda compra.
- **Refresh token rotativo em vez de JWT longo**: o access token vale poucos minutos e o refresh é opaco, guardado só como SHA-256 e trocado a cada uso. Reapresentar um refresh já usado revoga a família inteira, o que limita o dano de um vazamento; a alternativa, um JWT de vida longa, não pode ser revogado antes de expirar.
- **OTP derivado por HMAC e de uso único em vez de armazenado**: o código de 6 dígitos é calculado por HMAC-SHA256 (chave `app.compra.otp-key`) sobre os dados da compra pendente (rederivado a partir dos valores lidos do banco) e recalculado na confirmação, em vez de ser guardado. A chave é distinta do segredo do JWT. Um hash unidirecional impediria exibir o código ao colaborador, e guardar o código em claro deixaria um segredo reversível no banco. Esse mecanismo **substitui o SMS** que existiria num fluxo real, e é uma simplificação de estudo, não um desenho recomendado para uso real.

### Por que livro-razão (ledger) e centavos (`long`)

- Valores monetários são sempre inteiros em centavos (`BIGINT` no PostgreSQL, `long` em Java), nunca `double`/`float`, com validação `@Positive` na API e `CHECK (valor_centavos > 0)` no banco.
- O saldo não existe como coluna mutável: é sempre a soma dos lançamentos (`CREDITO` + `ESTORNO` − `DEBITO`), convertida de `NUMERIC` (`SUM(BIGINT)`) para `long` exato via `BalanceAmounts.exactLong` (sem truncamento silencioso).
- O extrato ordena deterministicamente por `(criado_em DESC, id DESC)` com `size` máximo de `100` e inclui `lancamentoEstornadoId` nos estornos.
- Triggers append-only em `lancamento` (`V2` `lancamento_append_only` para `UPDATE`/`DELETE` e `V3` `lancamento_no_truncate` para `TRUNCATE`) e em `compra_idempotencia` (`V4`) bloqueiam mutações diretas no banco (não impedem DDL administrativo de dono/superusuário).

### Concorrência, ordem de locks e defesa em profundidade

- **Bloqueio pessimista na carteira**: crédito (`WalletService`), compra (`PurchaseService`) e estorno (`ReversalTransactionService`) executam `SELECT ... FROM carteira WHERE id = ? FOR UPDATE` via `JdbcTemplate` (SQL literal, sem cache L1).
- **Lock transacional de idempotência**: a compra adquire `pg_advisory_xact_lock(hash64(estabelecimento_id, idempotency_key))` antes de consultar `compra_idempotencia`.
- **Timeout configurável (`app.wallet.lock-timeout`)**: padrão **`5s`** (configurável por propriedade; `SET LOCAL lock_timeout`), convertendo `SQLState 55P03` em `503 Service Unavailable` (`ProblemDetail`).
- **Ordem fixa sem deadlock**: a compra sempre adquire `advisory → carteira`; a confirmação de compra pendente adquire `advisory → compra_pendente → carteira`; estorno e crédito adquirem apenas `carteira`. Como nenhuma operação inverte essa ordem e o `INSERT` em `lancamento` adquire `FOR KEY SHARE` na mesma linha de `carteira` já bloqueada por `FOR UPDATE`, operações concorrentes serializam sem deadlock.
- **Estorno e índice único parcial (`V6__unique_purchase_reversal.sql`)**: a ordem de validação no estorno é fixa (`404` compra inexistente → `422` tipo `!= DEBITO` → `403` dono diferente, incluindo `uid` sem vínculo de estabelecimento → `FOR UPDATE` na carteira → reconsulta `409` → `INSERT ESTORNO`). Como defesa em profundidade, `uq_lancamento_estornado_id` (`UNIQUE (lancamento_estornado_id) WHERE lancamento_estornado_id IS NOT NULL`) garante unicidade no banco; `ReversalService` intercepta `PSQLException` com `SQLState 23505` e constraint exata `uq_lancamento_estornado_id` fora da transação abortada e converte em `409` (relançando outras constraints ou `23503`).

### Idempotência

- Cabeçalho `Idempotency-Key` obrigatório (1 a 128 caracteres não brancos; fora disso, `400 ProblemDetail`).
- O hash da requisição é `SHA-256` da string canônica tipada `carteiraId=<id>|valorCentavos=<long>` (replays com JSON reordenado ou reformatado devolvem o mesmo snapshot `201`, não `409`).
- A consulta de idempotência ocorre **antes** de saldo/categoria; falhas (`400`/`403`/`404`/`422`/`503`) sofrem rollback e **não consomem** a chave.
- A resposta `201` original é gravada como snapshot imutável em `compra_idempotencia` (com FK para `lancamento` restaurada em `V5`), nunca modificada pelo estorno: um replay tardio após estorno devolve o snapshot original sem novo débito.

### Autenticação JWT e `ProblemDetail` (RFC 9457)

- `JWT_SECRET` é obrigatório no boot (fail-fast, sem default, não branco, mínimo 32 bytes UTF-8); `NimbusJwtDecoder` fixa `MacAlgorithm.HS256`, exige `exp`, `iat`, `iss = beneficios-api`, `perfil` válido e `uid` UUID, com `clockSkew = 0`.
- `JwtAuthenticationConverter` mapeia `perfil` → `ROLE_<perfil>`; a identidade do colaborador/estabelecimento vem sempre do claim `uid`, nunca do corpo.
- Todos os erros HTTP (`400`, `401`, `403`, `404`, `405`, `409`, `415`, `422`, `423`, `503`) retornam `application/problem+json;charset=UTF-8` com `detail` sanitizado (`ApiExceptionHandler` + `AuthenticationEntryPoint`/`AccessDeniedHandler`).

### Spring Boot `4.0.10` e overrides de dependências

- A versão inicial do projeto usava Spring Boot `4.0.2`, mas o scan Trivy no CI sobre os 100 pacotes Java de `/app/app.jar` (`c86e173`) apontou **84 CVEs** do BOM `4.0.2` (`10 CRITICAL`, `32 HIGH`, `35 MEDIUM`, `7 LOW`).
- Por isso, o parent foi atualizado para **Spring Boot `4.0.10`** (`tomcat 11.0.27`, `spring-framework 7.0.11`, `jackson 3.1.8/2.21.8`, `spring-security 7.0.9`, `logback 1.5.38`, `log4j-api 2.25.5`), mantendo dois overrides em `pom.xml`: `postgresql.version=42.7.15` (BOM traz `42.7.14`) e `hibernate.version=7.2.26.Final` (BOM traz `7.2.25.Final`).
- Após a atualização (`8dac450` e seguintes), o job `dependency-scan` reporta **0 vulnerabilidades** nos 100 pacotes Java analisados.

## Limites conhecidos (lista honesta)

- **Idempotência sem TTL**: chaves gravadas em `compra_idempotencia` não expiram nem possuem rotina de expurgo.
- **Crédito sem idempotência**: `POST /carteiras/{id}/creditos` não aceita nem controla `Idempotency-Key`.
- **Access token em voo não é revogado (15 min)**: o logout e a revogação da família de refresh não invalidam um access token já emitido, que segue válido até expirar. HS256 simétrico foi adotado por ser monolito de estudo com emissor e verificador únicos.
- **Colisão conservadora no refresh**: refresh concorrente com o mesmo valor revoga a família inteira, e o cliente volta ao login (detalhes na seção do refresh).
- **OTP exibido ao colaborador pela API substitui o SMS**: o código é derivado por HMAC e lido em `GET /carteiras/me/confirmacoes`; num fluxo real ele iria por um canal separado. Desenho de estudo.
- **Pendentes expiram por consulta, sem job**: compras pendentes são marcadas como expiradas ao listar ou confirmar; não há tarefa agendada.
- **`refresh_token` cresce sem purga**: não há job de limpeza, e cada login cria uma família nova.
- **Teto de pendentes e negação de serviço limitada**: para conter tentativa de adivinhar o OTP (6 dígitos, 3 tentativas por pendente), há no máximo 2 pendentes por (estabelecimento, carteira) e 5 por carteira nos últimos 5 minutos, em qualquer estado exceto confirmada (esgotadas e expiradas continuam contando dentro da janela). Excedido o teto, a criação responde `409`. Consequência aceita: um estabelecimento pode ocupar as vagas de uma carteira por até 5 minutos. Não há rate limit geral.
- **Teto de pendentes disputa a trava da carteira**: criar uma pendente (`POST /compras` com valor `>=` limite) trava a carteira para contar o teto e compete com compras e créditos legítimos; com `lock_timeout` de 5 s, a espera excedida vira `503`.
- **O teto limita, mas não elimina, o palpite do OTP**: estimativa (hipótese, não medida) de cerca de 5 pendentes por 5 minutos por carteira, com 3 tentativas cada: 15 palpites contra 10^6 códigos, ~1,5e-5 por janela. Sob ataque contínuo, algo da ordem de 0,4% ao dia por carteira-alvo, e só com estabelecimentos cooperando (o teto por estabelecimento é 2).
- **Colaborador esgota a própria pendente**: 3 erros de código esgotam a pendente, que segue ocupando 1 das 2 vagas por 5 minutos. O `409` do teto e o `409` de chave/pendente expirada têm o mesmo status e se distinguem pelo `detail`.
- **Chave do OTP distinta e rotação**: `app.compra.otp-key` precisa ser diferente de `JWT_SECRET` (o boot recusa chaves iguais) e ter ao menos 32 bytes. Após a troca da chave, a listagem e a confirmação recalculam o OTP com a nova chave. Consulte a listagem novamente antes de confirmar a compra, pois o código anterior pode ter mudado. A troca preserva a pendência e seu prazo de validade. Uma instância pública, num novo deploy, precisa de chave própria; os valores de `.env.example`, Compose e CI são apenas exemplos.
- **Mudar `otp-limite-centavos` entre versões**: o limite define se uma compra vira pendente (`202`) ou é debitada direto (`201`). Alterá-lo pode fazer o replay de uma chave antiga divergir do resultado original.
- **App iOS sem suporte a compra de valor alto**: o app atual não trata compra `>=` limite (`202`, sem recibo), nem renova a sessão por refresh, nem diferencia o `401` de código OTP errado de sessão expirada. Isso depende da Fase 3 do app, que também precisa de refresh em requisição única (single-flight) para não disparar a colisão conservadora descrita acima. Até lá, o app volta ao login a cada 15 minutos.
- **Ramo `23505 -> 409` do estorno**: testado de forma automatizada por injeção/mock unitário em `ReversalServiceTest` (não por corrida real com a reconsulta ativa). Os mecanismos de concorrência (`FOR UPDATE` da carteira, `FOR UPDATE` do estorno, reconsulta pós-lock, índice único parcial V6 e `pg_advisory_xact_lock`) foram verificados por provas de remoção/mutação executadas e relatadas durante a revisão do projeto.
- **Ordem `404 -> 422 -> 403` no estorno (risco residual aceito)**: como a existência e o tipo do lançamento são verificados antes da autoria, um `ESTABELECIMENTO` autenticado pode inferir a existência e o tipo (compra ou crédito/estorno) de um ID de lançamento que não lhe pertence. Decisão consciente sem exposição de saldo, cliente ou valor; mitigação possível seria devolver `404` uniforme para lançamento alheio.
- **Testes de crédito concorrente**: provam ausência de deadlock e soma exata dos lançamentos; a exclusividade do `FOR UPDATE` é comprovada nos testes determinísticos com `FOR SHARE` e leitura pós-lock.
- **Scan SCA (`dependency-scan`)**: informativo (`exit-code: 0`, não bloqueia build), usa um único scanner (Trivy) e cobre apenas bibliotecas Java em `/app/app.jar` (`vuln-type: library`, `Type == jar`), sem auditar pacotes de SO da imagem base Ubuntu (`eclipse-temurin:17-jre`).
- **Docker Compose nativo**: validado no runner `ubuntu-latest` do GitHub Actions (`compose-smoke`), não diretamente no host local de desenvolvimento (onde o plugin nativo `docker compose` não está instalado; no host a validação usou `docker:cli` contra o daemon Colima).
- **Estorno total apenas**: não há estorno parcial nem cancelamento por outros perfis.
- **Sem rate limit**: nenhum controle de taxa por IP ou usuário, inclusive em login, refresh e confirmação de OTP (o limite de 3 tentativas vale por compra pendente, não por origem).
- **Seed e credenciais demonstrativas**: a senha local `password` existe apenas no perfil `local` (`R__seed_local_users.sql` e `scripts/demo.sh`), exclusivamente com dados fictícios.
- **Swagger UI / OpenAPI públicos e imagens sem digest**: `/v3/api-docs/**` e `/swagger-ui/**` são `permitAll()` em qualquer perfil (usados também no `HEALTHCHECK`), e as imagens base Docker usam tags móveis sem `@sha256`.
- **Verificação restrita a ambiente local e CI**: escopo da API REST monolítica com PostgreSQL; o app iOS é mantido em outro repositório e não é coberto pelos testes deste.

## CI (GitHub Actions)

O workflow [.github/workflows/ci.yml](.github/workflows/ci.yml) executa três jobs em `ubuntu-latest` (todas as actions fixadas por commit SHA):

- `verify`: valida Docker (`docker info`), `docker compose config --quiet` e executa `./mvnw --batch-mode --no-transfer-progress verify` com Java 17.
- `compose-smoke`: sobe PostgreSQL e API com `docker compose up -d --build --wait` (variáveis fictícias), valida `GET /v3/api-docs` (`200`) e `POST /auth/login` com o seed local e derruba com `docker compose down -v`.
- `dependency-scan`: constrói a imagem Docker e executa Trivy em modo informativo (`image` / `vuln-type: library`, `exit-code: 0`) publicando a tabela de vulnerabilidades Java no Job Summary.
