-- Aditiva: nenhuma tabela existente muda. A chave vale por usuário de RH, como a da compra vale por estabelecimento.
-- Créditos anteriores à V10 não têm chave registrada.
CREATE TABLE credito_idempotencia (
    rh_id UUID NOT NULL REFERENCES app_user(id),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 128 AND btrim(idempotency_key) <> ''),
    hash_sha256 CHAR(64) NOT NULL CHECK (hash_sha256 ~ '^[0-9a-f]{64}$'),
    status_code SMALLINT NOT NULL CHECK (status_code = 201),
    response_body TEXT NOT NULL,
    lancamento_id BIGINT NOT NULL UNIQUE REFERENCES lancamento(id),
    criado_em TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (rh_id, idempotency_key)
);

CREATE FUNCTION reject_credito_idempotencia_mutation() RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'credito_idempotencia is append-only; UPDATE, DELETE and TRUNCATE are forbidden';
END;
$$;

CREATE TRIGGER credito_idempotencia_append_only
    BEFORE UPDATE OR DELETE ON credito_idempotencia
    FOR EACH ROW EXECUTE FUNCTION reject_credito_idempotencia_mutation();

CREATE TRIGGER credito_idempotencia_no_truncate
    BEFORE TRUNCATE ON credito_idempotencia
    FOR EACH STATEMENT EXECUTE FUNCTION reject_credito_idempotencia_mutation();
