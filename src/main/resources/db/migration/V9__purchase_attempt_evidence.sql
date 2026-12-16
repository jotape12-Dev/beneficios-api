-- Evidência de tentativas de compra (M1). Migração ADITIVA: nenhuma tabela de V1–V8 é alterada.
-- Uma tentativa NÃO é lançamento financeiro: nenhum saldo é calculado a partir destas tabelas.
-- Nunca armazenar código OTP, Idempotency-Key ou token. Histórico anterior à V9 não é reconstruído.

-- Projeção do estado atual: uma linha por tentativa lógica. Pode sofrer UPDATE (estado/versão).
CREATE TABLE tentativa_compra (
    id UUID PRIMARY KEY,
    estabelecimento_id UUID NOT NULL REFERENCES estabelecimento(id),
    carteira_id UUID NOT NULL REFERENCES carteira(id),
    titular_id UUID NOT NULL REFERENCES app_user(id),
    valor_centavos BIGINT NOT NULL CHECK (valor_centavos > 0),
    moeda CHAR(3) NOT NULL DEFAULT 'BRL' CHECK (moeda = 'BRL'),
    categoria_carteira VARCHAR(20) NOT NULL CHECK (categoria_carteira IN ('REFEICAO', 'ALIMENTACAO')),
    categoria_aceita VARCHAR(20) NOT NULL CHECK (categoria_aceita IN ('REFEICAO', 'ALIMENTACAO')),
    estado VARCHAR(30) NOT NULL CHECK (estado IN
        ('APPROVED', 'DECLINED', 'PENDING_CONFIRMATION', 'EXPIRED', 'EXHAUSTED', 'REVERSED')),
    motivo VARCHAR(40) CHECK (motivo IN ('INSUFFICIENT_FUNDS', 'CATEGORY_MISMATCH', 'PENDING_LIMIT_REACHED',
        'CONFIRMATION_EXPIRED', 'CONFIRMATION_ATTEMPTS_EXHAUSTED')),
    compra_pendente_id UUID UNIQUE REFERENCES compra_pendente(id),
    lancamento_id BIGINT UNIQUE REFERENCES lancamento(id),
    estorno_lancamento_id BIGINT UNIQUE REFERENCES lancamento(id),
    versao INT NOT NULL DEFAULT 1 CHECK (versao >= 1),
    ocorrido_em TIMESTAMPTZ NOT NULL,
    atualizado_em TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_tentativa_titular_ocorrido ON tentativa_compra (titular_id, ocorrido_em DESC, id DESC);

-- Histórico de eventos: somente inserção (mesma garantia do livro-razão).
CREATE TABLE tentativa_evento (
    id UUID PRIMARY KEY,
    tentativa_id UUID NOT NULL REFERENCES tentativa_compra(id),
    sequencia INT NOT NULL CHECK (sequencia >= 1),
    tipo VARCHAR(40) NOT NULL CHECK (tipo IN ('DECIDED', 'PENDING_CREATED', 'CONFIRMATION_FAILED',
        'CONFIRMATION_DECLINED', 'CONFIRMED', 'EXPIRED', 'EXHAUSTED', 'REVERSED')),
    estado VARCHAR(30) NOT NULL CHECK (estado IN
        ('APPROVED', 'DECLINED', 'PENDING_CONFIRMATION', 'EXPIRED', 'EXHAUSTED', 'REVERSED')),
    motivo VARCHAR(40) CHECK (motivo IN ('INSUFFICIENT_FUNDS', 'CATEGORY_MISMATCH', 'PENDING_LIMIT_REACHED',
        'CONFIRMATION_CODE_INVALID', 'CONFIRMATION_EXPIRED', 'CONFIRMATION_ATTEMPTS_EXHAUSTED')),
    regra_versao VARCHAR(40),
    saldo_disponivel_centavos BIGINT CHECK (saldo_disponivel_centavos IS NULL OR motivo = 'INSUFFICIENT_FUNDS'),
    ocorrido_em TIMESTAMPTZ NOT NULL,
    registrado_em TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_tentativa_evento_sequencia UNIQUE (tentativa_id, sequencia)
);

CREATE FUNCTION reject_tentativa_evento_mutation() RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'tentativa_evento is append-only; UPDATE, DELETE and TRUNCATE are forbidden';
END;
$$;

CREATE TRIGGER tentativa_evento_append_only
    BEFORE UPDATE OR DELETE ON tentativa_evento
    FOR EACH ROW EXECUTE FUNCTION reject_tentativa_evento_mutation();

CREATE TRIGGER tentativa_evento_no_truncate
    BEFORE TRUNCATE ON tentativa_evento
    FOR EACH STATEMENT EXECUTE FUNCTION reject_tentativa_evento_mutation();
