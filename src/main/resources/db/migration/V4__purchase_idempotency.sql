CREATE TABLE compra_idempotencia (
    estabelecimento_id UUID NOT NULL REFERENCES estabelecimento(id),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 128),
    hash_sha256 CHAR(64) NOT NULL CHECK (hash_sha256 ~ '^[0-9a-f]{64}$'),
    status_code SMALLINT NOT NULL CHECK (status_code = 201),
    response_body TEXT NOT NULL,
    lancamento_id BIGINT NOT NULL UNIQUE,
    criado_em TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (estabelecimento_id, idempotency_key)
);

CREATE FUNCTION reject_compra_idempotencia_mutation() RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'compra_idempotencia is append-only; UPDATE, DELETE and TRUNCATE are forbidden';
END;
$$;

CREATE TRIGGER compra_idempotencia_append_only
    BEFORE UPDATE OR DELETE ON compra_idempotencia
    FOR EACH ROW EXECUTE FUNCTION reject_compra_idempotencia_mutation();

CREATE TRIGGER compra_idempotencia_no_truncate
    BEFORE TRUNCATE ON compra_idempotencia
    FOR EACH STATEMENT EXECUTE FUNCTION reject_compra_idempotencia_mutation();
