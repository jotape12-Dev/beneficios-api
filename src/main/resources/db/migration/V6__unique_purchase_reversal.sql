CREATE UNIQUE INDEX uq_lancamento_estornado_id
    ON lancamento (lancamento_estornado_id)
    WHERE lancamento_estornado_id IS NOT NULL;
