CREATE TRIGGER lancamento_no_truncate
    BEFORE TRUNCATE ON lancamento
    FOR EACH STATEMENT
    EXECUTE FUNCTION reject_lancamento_mutation();
