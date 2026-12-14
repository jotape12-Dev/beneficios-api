ALTER TABLE compra_idempotencia
    ADD CONSTRAINT fk_compra_idempotencia_lancamento
    FOREIGN KEY (lancamento_id) REFERENCES lancamento(id);

ALTER TABLE compra_idempotencia
    ADD CONSTRAINT chk_compra_idempotencia_key_not_blank
    CHECK (btrim(idempotency_key) <> '');
