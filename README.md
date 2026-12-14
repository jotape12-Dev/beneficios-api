# Benefícios API

API REST de estudo para uma carteira de benefícios corporativos (`REFEICAO` e `ALIMENTACAO`), escrita em Java 17 e Spring Boot 4.0.10 com PostgreSQL, Flyway, Spring Security (JWT) e Testcontainers.

## O que é e o que NÃO é

- **O que é**: projeto de estudo e portfólio técnico focado em modelagem financeira em livro-razão (valores inteiros em centavos), autenticação/autorização por perfil com JWT, tratamento padronizado de erros (`ProblemDetail`, RFC 9457), testes automatizados com PostgreSQL real e pipeline de CI com validação de subida via Docker Compose.
- **O que NÃO é**: não é um sistema em produção, não foi validado em ambiente de produção e não representa nenhuma empresa real. Todos os usuários, senhas, carteiras e segredos de exemplo são 100% fictícios. O escopo deste repositório é exclusivamente a API (não inclui app mobile, mensageria/Kafka, Redis ou arquitetura de microsserviços).

## Estado atual dos endpoints

| Método | Rota | Perfil | Estado no código atual |
|---|---|---|---|
| `POST` | `/auth/login` | Público | Implementado |
| `POST` | `/carteiras/{id}/creditos` | `RH` | Implementado |
| `GET` | `/carteiras/me/saldo` | `COLABORADOR` | Implementado |
| `GET` | `/carteiras/me/extrato` | `COLABORADOR` | Implementado |
| `POST` | `/compras` | `ESTABELECIMENTO` | **Em desenvolvimento** |
| `POST` | `/compras/{id}/estorno` | `ESTABELECIMENTO` | **Em desenvolvimento** |

## Como rodar em 3 comandos (Docker Compose)

### Pré-requisitos

- Docker ativo com o plugin **`docker compose`** (Compose v2) instalado no host.
  - Em setups com `docker` + `colima` via Homebrew sem o plugin nativo (`docker compose` retornando `unknown command`), instale o plugin `docker-compose` ou utilize a imagem oficial `docker:cli` apontando para o socket do Docker.
- O `Dockerfile` é multi-stage (`eclipse-temurin:17-jdk` → `eclipse-temurin:17-jre`), portanto não é necessário ter Java ou Maven instalados no host para subir via Compose.

### Subir banco e API

```bash
cp .env.example .env
docker compose up -d --build --wait
curl -sS http://localhost:8080/v3/api-docs | head -c 200
```

- A API responde em `http://localhost:8080` e o Swagger UI em `http://localhost:8080/swagger-ui.html`.
- Para encerrar e remover containers e volumes: `docker compose down -v`.
- **Segredos**: `DB_PASSWORD` e `JWT_SECRET` são obrigatórios via ambiente ou `.env` (sem valores padrão no `docker-compose.yml`). Nunca versione o arquivo `.env`.

### Dados fictícios do perfil `local`

O `docker-compose.yml` inicia a API com `SPRING_PROFILES_ACTIVE=local`, executando a migração repetível `db/local/R__seed_local_users.sql` (senha local para todos os usuários fictícios: `password`):

- `rh.demo@example.invalid` — perfil `RH`
- `colaborador.demo@example.invalid` — perfil `COLABORADOR`
  - Carteira `REFEICAO`: `10000000-0000-0000-0000-000000000001`
  - Carteira `ALIMENTACAO`: `10000000-0000-0000-0000-000000000002`
- `colaborador.outro@example.invalid` — perfil `COLABORADOR` (sem carteiras no seed)
- `estabelecimento.demo@example.invalid` — perfil `ESTABELECIMENTO` (categoria `REFEICAO`)

## Como rodar os testes

O repositório usa Maven Wrapper (`./mvnw`, sem necessidade de Maven global) com Java 17. Os testes de integração sobem PostgreSQL real via Testcontainers e exigem Docker em execução:

```bash
./mvnw verify
```

Em macOS usando **Colima** (quando `/var/run/docker.sock` não está no host), informe `DOCKER_HOST` e `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE` para o Testcontainers e o Ryuk encontrarem o socket corretamente:

```bash
DOCKER_HOST="unix://${HOME}/.colima/default/docker.sock" \
TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE="/var/run/docker.sock" \
./mvnw verify
```

## Exemplos `curl`

### 1. Login (`POST /auth/login`) — implementado

```bash
TOKEN_RH=$(curl -sS -X POST http://localhost:8080/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"rh.demo@example.invalid","password":"password"}' \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["accessToken"])')

TOKEN_COLAB=$(curl -sS -X POST http://localhost:8080/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"colaborador.demo@example.invalid","password":"password"}' \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["accessToken"])')
```

### 2. Crédito em carteira (`POST /carteiras/{id}/creditos`) — implementado

Credita R$ 500,00 (`50000` centavos) na carteira `REFEICAO` do colaborador fictício usando o token de `RH`:

```bash
curl -sS -X POST http://localhost:8080/carteiras/10000000-0000-0000-0000-000000000001/creditos \
  -H "Authorization: Bearer ${TOKEN_RH}" \
  -H 'Content-Type: application/json' \
  -d '{"valorCentavos":50000}'
```

### 3. Consulta de saldo (`GET /carteiras/me/saldo`) — implementado

Retorna o saldo por carteira do colaborador autenticado (identificado exclusivamente pelo claim `uid` do JWT):

```bash
curl -sS http://localhost:8080/carteiras/me/saldo \
  -H "Authorization: Bearer ${TOKEN_COLAB}"
```

### 4. Consulta de extrato paginado (`GET /carteiras/me/extrato`) — implementado

Retorna lançamentos ordenados do mais recente para o mais antigo (`criado_em DESC, id DESC`, `size` entre `1` e `100`):

```bash
curl -sS "http://localhost:8080/carteiras/me/extrato?page=0&size=20" \
  -H "Authorization: Bearer ${TOKEN_COLAB}"
```

### 5. Compra (`POST /compras`) — **em desenvolvimento**

> Este endpoint ainda **não existe** no código atual da branch `main` (previsto para a próxima etapa). O exemplo abaixo ilustra apenas o contrato planejado.

```bash
# Em desenvolvimento — ainda não disponível na API atual
curl -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: compra-demo-0001' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":3500}'
```

### 6. Repetição idempotente (`POST /compras`) — **em desenvolvimento**

> Ainda **não implementado** no código atual. Reenviar a mesma `Idempotency-Key` com o mesmo corpo devolverá o snapshot gravado da resposta original sem debitar novamente; com corpo diferente retornará `409 Conflict`.

```bash
# Em desenvolvimento — ainda não disponível na API atual
curl -sS -X POST http://localhost:8080/compras \
  -H "Authorization: Bearer ${TOKEN_ESTAB}" \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: compra-demo-0001' \
  -d '{"carteiraId":"10000000-0000-0000-0000-000000000001","valorCentavos":3500}'
```

### 7. Estorno (`POST /compras/{id}/estorno`) — **em desenvolvimento**

> Ainda **não implementado** no código atual. Realizará estorno total, sem corpo, uma única vez por compra (segundo estorno retornará `409 Conflict`).

```bash
# Em desenvolvimento — ainda não disponível na API atual
curl -sS -X POST http://localhost:8080/compras/1/estorno \
  -H "Authorization: Bearer ${TOKEN_ESTAB}"
```

## Decisões

As decisões abaixo separam explicitamente o que já está implementado na `main` do desenho definido para as próximas etapas.

### Por que livro-razão (ledger) e centavos (`long`) — implementado

- Todos os valores monetários são armazenados como inteiros em centavos (`BIGINT` no PostgreSQL, `long` em Java), nunca `double`/`float`, evitando erros de ponto flutuante.
- Valores devem ser estritamente positivos (`@Positive` na API e `CHECK (valor_centavos > 0)` na tabela `lancamento`).
- O saldo nunca é uma coluna editada diretamente: é calculado pela soma dos lançamentos (`CREDITO` + `ESTORNO` − `DEBITO`), garantindo rastreabilidade completa. Como `SUM(BIGINT)` no PostgreSQL retorna `NUMERIC`, a conversão para `long` usa checagem exata (`BigDecimal.longValueExact()`) para impedir truncamento silencioso.
- O extrato é ordenado de forma determinística por `(criado_em DESC, id DESC)` com limite máximo de `size = 100`.

### Triggers append-only na tabela `lancamento` — implementado

- As migrações `V2__wallet_ledger.sql` e `V3__prevent_lancamento_truncate.sql` instalam dois triggers no PostgreSQL:
  - `lancamento_append_only` (`BEFORE UPDATE OR DELETE FOR EACH ROW`)
  - `lancamento_no_truncate` (`BEFORE TRUNCATE FOR EACH STATEMENT`)
- **O que cobrem**: bloqueiam mutações (`UPDATE`, `DELETE` e `TRUNCATE`) diretamente no banco de dados, inclusive fora da camada Java.
- **O que não cobrem**: não impedem operações DDL executadas por um papel com privilégio de dono da tabela ou superusuário (`DROP TRIGGER`, `ALTER TABLE ... DISABLE TRIGGER`, `DROP TABLE`).

### Concorrência — implementado no crédito; desenho definido para compra e estorno

- **Implementado hoje (`WalletService.credit`)**: cada crédito define `SET LOCAL lock_timeout = '2s'` e adquire bloqueio pessimista na linha da carteira (`SELECT id FROM carteira WHERE id = ? FOR UPDATE`) antes de inserir o lançamento; se houver timeout de lock (`SQLState 55P03`), a API retorna `503 Service Unavailable` em `ProblemDetail`.
- **Desenho para compras e estornos (em desenvolvimento)**:
  - Ordem fixa de locks para evitar deadlocks: a **compra** adquire primeiro o `pg_advisory_xact_lock` da chave de idempotência e depois `SELECT ... FOR UPDATE` na carteira; o **estorno** adquire somente `SELECT ... FOR UPDATE` na carteira (nunca inverte a ordem).
  - O `INSERT` em `lancamento` adquire `FOR KEY SHARE` na linha referenciada de `carteira` por causa da chave estrangeira, serializando de forma segura com `FOR UPDATE` sem gerar deadlock (a ser comprovado por teste de concorrência dedicado).

### Idempotência — desenho definido para compras (em desenvolvimento)

- Cabeçalho `Idempotency-Key` obrigatório, não vazio e com no máximo 128 caracteres (fora disso, `400 ProblemDetail`).
- Ordem fixa na transação de compra:
  1. `pg_advisory_xact_lock` sobre o hash de `(estabelecimento_id, idempotency_key)`;
  2. Consulta da chave **antes** das validações de saldo e categoria: se existir com o mesmo hash SHA-256 da string canônica tipada (`carteiraId=<id>|valorCentavos=<long>`), devolve o **snapshot imutável** gravado da resposta original (mesmo status e corpo, sem recalcular com saldo atual); se existir com hash diferente, retorna `409 Conflict`;
  3. `SELECT ... FOR UPDATE` na carteira;
  4. Validação de categoria compatível e saldo suficiente (`422`);
  5. Gravação do lançamento `DEBITO` e do registro de idempotência/snapshot na mesma transação.
- Uma constraint `UNIQUE (estabelecimento_id, idempotency_key)` atua como rede de segurança sem depender da captura de `23505` dentro de transação abortada (`25P02`) no PostgreSQL.
- Falhas (`400`, `403`, `404`, `422`) sofrem rollback e **não consomem** a `Idempotency-Key`.

### Estorno — desenho definido (em desenvolvimento)

- Estorno total, sem corpo e sem revalidar categoria, seguindo ordem fixa: `404` se o lançamento não existe → `422` se `tipo != DEBITO` → `403` se o `uid` autenticado não é o estabelecimento dono da compra (antes de `409`, para não vazar se já houve estorno) → `SELECT ... FOR UPDATE` da carteira → reconsulta de estorno existente (`409`) → inserção do lançamento `ESTORNO` ligado ao original, com índice único parcial em `lancamento_estornado_id` (`WHERE NOT NULL`) como rede de segurança.

### Autenticação e autorização com JWT — implementado

- `JWT_SECRET` é validado no boot (fail-fast, sem default): precisa ser não branco e ter ao menos 32 bytes UTF-8.
- Assinatura simétrica HS256 fixada no `NimbusJwtDecoder` (rejeita `alg` divergente ou `none`).
- Tokens expiram em 1 hora, emitem e exigem `exp` e `iat` não nulos, validam o emissor `beneficios-api` e usam `clockSkew = 0` (`Duration.ZERO`).
- `JwtAuthenticationConverter` mapeia o claim `perfil` para `ROLE_<perfil>` (`RH`, `COLABORADOR`, `ESTABELECIMENTO`), evitando o comportamento padrão do Spring Security de ler `scope`/`scp`.
- A identidade do colaborador/estabelecimento é sempre derivada do claim `uid` (UUID validado) no backend, nunca do corpo da requisição.
- Senhas são armazenadas com BCrypt; falhas de login retornam `401` genérico em `ProblemDetail` sem distinguir usuário inexistente de senha incorreta.

### Erros padronizados em `ProblemDetail` (RFC 9457) — implementado

- Erros de domínio e validação retornam `application/problem+json` via `ApiExceptionHandler` (`@RestControllerAdvice`).
- Falhas da camada de segurança (`401` e `403`) são respondidas diretamente por `AuthenticationEntryPoint` e `AccessDeniedHandler` em `SecurityConfiguration`, pois não passam pelo `@RestControllerAdvice`.

### Versão do Spring Boot e overrides de dependências — implementado

- O briefing original fixava Spring Boot `4.0.2`; porém, o scan SCA automatizado com Trivy sobre os **100 pacotes Java** da imagem construída (`/app/app.jar`, no commit `c86e173`) revelou **84 vulnerabilidades** originadas do BOM `4.0.2` (`10 CRITICAL`, `32 HIGH`, `35 MEDIUM`, `7 LOW`, concentradas em `tomcat-embed-core 11.0.15`, `spring-webmvc 7.0.3`, `spring-boot 4.0.2`, `jackson 3.0.4/2.20.2` e `spring-data-commons 4.0.2`).
- Por decisão explícita do usuário (exceção documentada ao briefing), o parent Maven foi atualizado para **Spring Boot `4.0.10`** (mesma linha `4.0.x`), elevando nativamente `tomcat` (`11.0.27`), `spring-framework` (`7.0.11`), `jackson` (`3.1.8` / `2.21.8`), `spring-security` (`7.0.9`, dispensando o override anterior), `logback` (`1.5.38`) e `log4j-api` (`2.25.5`).
- Permanecem dois overrides por propriedade em `pom.xml`:
  - `postgresql.version=42.7.15` (BOM `4.0.10` traz `42.7.14`): mantém a mitigação contra `CVE-2026-42198` (confirmado na GitHub Advisory API) e CVEs prováveis (`CVE-2026-54291`, `CVE-2026-134841`).
  - `hibernate.version=7.2.26.Final` (BOM `4.0.10` traz `7.2.25.Final`): mantém a mitigação contra o CVE provável em `hibernate-core` (`CVE-2026-133442`).
- No scan Trivy do CI após a atualização (`8dac450`, run `49386827847`), os **100 pacotes Java** analisados em `/app/app.jar` passaram a **0 vulnerabilidades** (`0 CRITICAL`, `0 HIGH`, `0 MEDIUM`, `0 LOW`).

## Limites conhecidos (lista honesta)

- **Escopo ainda em progresso**: os endpoints `POST /compras` e `POST /compras/{id}/estorno` (com seus testes de idempotência, concorrência e estorno) ainda estão em desenvolvimento e não fazem parte do código atual na `main`.
- **Idempotência sem TTL**: no desenho previsto para compras, as chaves de idempotência não expiram nem possuem rotina de expurgo.
- **Crédito sem idempotência**: `POST /carteiras/{id}/creditos` não aceita nem controla `Idempotency-Key`.
- **JWT stateless de 1 hora sem revogação/refresh e com HS256**: tokens emitidos permanecem válidos até expirarem (sem denylist/logout server-side nem refresh token); HS256 foi adotado por se tratar de um monolito de estudo com único emissor/verificador.
- **Ordem `404` antes de `403` no estorno (previsto)**: ao verificar existência do lançamento antes da autoria, um estabelecimento autenticado pode diferenciar um ID inexistente (`404`) de um ID pertencente a outro estabelecimento (`403`).
- **Sem app mobile e sem infraestrutura distribuída**: apenas API REST monolítica com PostgreSQL (sem Kafka, Redis, rate limiting ou deploy/publicação de imagem no CI).
- **Swagger UI e OpenAPI públicos**: `/v3/api-docs/**`, `/swagger-ui/**` e `/swagger-ui.html` ficam acessíveis sem autenticação em qualquer perfil (`permitAll()`), sem controle por perfil; `/v3/api-docs` também é usado no `HEALTHCHECK`. Aceito por se tratar de projeto de estudo e demonstração.
- **Imagens base Docker sem digest fixado**: `eclipse-temurin:17-jdk`, `eclipse-temurin:17-jre` (`Dockerfile`) e `postgres:16-alpine` (`docker-compose.yml`) usam tags móveis em vez de digests `@sha256` imutáveis.
- **Escopo do scan SCA no CI (`dependency-scan`)**: o Trivy roda de forma informativa (`exit-code: 0`, não bloqueia o build) sobre os **100 pacotes Java** de `/app/app.jar` (`vuln-type: library`, `Type == jar`, **0 achados** em `8dac450`), mas não inclui nem remedia pacotes de sistema operacional da imagem base Ubuntu (`eclipse-temurin:17-jre`) nem binários de sistema.
- **Nada verificado em produção**: todas as validações ocorrem apenas em ambiente local e no GitHub Actions com dados fictícios.

## CI (GitHub Actions)

O workflow [.github/workflows/ci.yml](.github/workflows/ci.yml) executa três jobs em `ubuntu-latest`:

- `verify`: valida `docker info` (Testcontainers), `docker compose config --quiet` e executa `./mvnw --batch-mode --no-transfer-progress verify` com Java 17.
- `compose-smoke`: sobe PostgreSQL e API com `docker compose up -d --build --wait` usando variáveis fictícias, verifica `GET /v3/api-docs` (`200`) e `POST /auth/login` com o seed local (checando o JWT retornado) e derruba tudo com `docker compose down -v`.
- `dependency-scan`: constrói a imagem Docker e executa Trivy em modo informativo (`image` / `vuln-type: library`, `exit-code: 0`) publicando a tabela de vulnerabilidades das dependências Java efetivas no Job Summary.
