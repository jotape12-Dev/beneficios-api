-- Refresh tokens opacos e rotativos. Só o hash SHA-256 do token é armazenado.
-- familia_expira_em: teto absoluto da família (data da raiz + app.jwt.refresh-absolute-ttl); a rotação nunca o ultrapassa.
-- Esta tabela PODE sofrer UPDATE (revogação/rotação); o livro-razão (lancamento) continua só de inserção.
CREATE TABLE refresh_token (
    id UUID PRIMARY KEY,
    usuario_id UUID NOT NULL REFERENCES app_user(id),
    familia_id UUID NOT NULL,
    token_hash CHAR(64) NOT NULL UNIQUE CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    criado_em TIMESTAMPTZ NOT NULL,
    expira_em TIMESTAMPTZ NOT NULL,
    familia_expira_em TIMESTAMPTZ NOT NULL,
    revogado_em TIMESTAMPTZ,
    substituido_por UUID REFERENCES refresh_token(id)
);

CREATE INDEX refresh_token_familia_idx ON refresh_token (familia_id);
