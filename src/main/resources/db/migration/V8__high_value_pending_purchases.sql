CREATE TABLE compra_pendente (
    id UUID PRIMARY KEY,
    estabelecimento_id UUID NOT NULL REFERENCES estabelecimento(id),
    criado_por UUID NOT NULL REFERENCES app_user(id),
    carteira_id UUID NOT NULL REFERENCES carteira(id),
    valor_centavos BIGINT NOT NULL CHECK (valor_centavos > 0),
    chave_idempotencia VARCHAR(128) NOT NULL CHECK (length(chave_idempotencia) BETWEEN 1 AND 128),
    hash_sha256 CHAR(64) NOT NULL CHECK (hash_sha256 ~ '^[0-9a-f]{64}$'),
    criado_em TIMESTAMPTZ NOT NULL,
    expira_em TIMESTAMPTZ NOT NULL,
    tentativas SMALLINT NOT NULL DEFAULT 0 CHECK (tentativas BETWEEN 0 AND 3),
    estado VARCHAR(20) NOT NULL CHECK (estado IN ('PENDENTE', 'CONFIRMADA', 'EXPIRADA', 'ESGOTADA')),
    lancamento_id BIGINT UNIQUE REFERENCES lancamento(id),
    confirmado_em TIMESTAMPTZ,
    CONSTRAINT uq_compra_pendente_estabelecimento_chave UNIQUE (estabelecimento_id, chave_idempotencia),
    CONSTRAINT ck_compra_pendente_lancamento_confirmacao
        CHECK ((estado = 'CONFIRMADA') = (lancamento_id IS NOT NULL))
);

CREATE INDEX idx_compra_pendente_carteira_estado_expira
    ON compra_pendente (carteira_id, estado, expira_em);
