CREATE TABLE estabelecimento (
    id UUID PRIMARY KEY REFERENCES app_user(id),
    categoria VARCHAR(20) NOT NULL CHECK (categoria IN ('REFEICAO', 'ALIMENTACAO'))
);

CREATE TABLE carteira (
    id UUID PRIMARY KEY,
    colaborador_id UUID NOT NULL REFERENCES app_user(id),
    categoria VARCHAR(20) NOT NULL CHECK (categoria IN ('REFEICAO', 'ALIMENTACAO'))
);

CREATE INDEX idx_carteira_colaborador_categoria_id
    ON carteira (colaborador_id, categoria, id);

CREATE TABLE lancamento (
    id BIGSERIAL PRIMARY KEY,
    carteira_id UUID NOT NULL REFERENCES carteira(id),
    estabelecimento_id UUID REFERENCES estabelecimento(id),
    tipo VARCHAR(20) NOT NULL CHECK (tipo IN ('CREDITO', 'DEBITO', 'ESTORNO')),
    valor_centavos BIGINT NOT NULL CHECK (valor_centavos > 0),
    lancamento_estornado_id BIGINT REFERENCES lancamento(id),
    criado_em TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_lancamento_carteira_criado_id
    ON lancamento (carteira_id, criado_em DESC, id DESC);

CREATE INDEX idx_lancamento_estabelecimento
    ON lancamento (estabelecimento_id) WHERE estabelecimento_id IS NOT NULL;

CREATE FUNCTION reject_lancamento_mutation() RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'lancamento is append-only; UPDATE and DELETE are forbidden';
END;
$$;

CREATE TRIGGER lancamento_append_only
    BEFORE UPDATE OR DELETE ON lancamento
    FOR EACH ROW EXECUTE FUNCTION reject_lancamento_mutation();
