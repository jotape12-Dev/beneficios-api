# Benefícios API

API de estudo para demonstrar autenticação e fundamentos de uma carteira de benefícios. Todos os dados e usuários de exemplo são fictícios. Este repositório não descreve nem representa um sistema em produção.

## Executar localmente

1. `cp .env.example .env`
2. `docker compose up --build`

A API fica em `http://localhost:8080`; Swagger UI em `/swagger-ui.html`. O perfil `local` executa seeds fictícios via Flyway. Os três usuários são `rh.demo@example.invalid`, `colaborador.demo@example.invalid` e `estabelecimento.demo@example.invalid`; senha local: `password`.

Para executar os testes: `./mvnw verify`. Os testes de integração iniciam PostgreSQL real via Testcontainers e requerem Docker.

Para encerrar os serviços: `docker compose down`.

## Login

`POST /auth/login` recebe `{"username":"colaborador.demo@example.invalid","password":"password"}` e retorna `accessToken`, `tokenType` e `expiresAt`. O JWT usa HS256, expira em uma hora e contém `sub`, `perfil` e `uid`; o decoder exige `exp` e `iat` não nulos, valida o emissor e usa tolerância de relógio zero. Configure `JWT_SECRET` com pelo menos 32 bytes UTF-8 e valor não branco; a aplicação falha no boot se estiver ausente ou inválido. O token é stateless, e somente os perfis `RH`, `COLABORADOR` e `ESTABELECIMENTO` são aceitos e convertidos em `ROLE_<perfil>`.

## Decisões e limites desta etapa

- O Flyway cria somente a tabela de usuários no perfil geral; uma migração repetível insere os usuários fictícios apenas no perfil `local`, ignorando conflitos.
- As senhas do seed são armazenadas com BCrypt. As credenciais demonstrativas são públicas e nunca devem ser reutilizadas.
- Dinheiro, carteiras, compras, autorização por perfil, idempotência, concorrência e estornos pertencem a etapas posteriores. Não há endpoints além do login.
- Erros de validação e credenciais são retornados em `ProblemDetail` (RFC 9457).
- Os pipelines atuais executam `./mvnw verify`; CI não publica imagens nem executa deploy.
