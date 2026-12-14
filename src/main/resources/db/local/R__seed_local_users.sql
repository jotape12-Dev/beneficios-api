-- Credenciais públicas, fictícias e exclusivamente locais. Nunca reutilize fora deste ambiente.
INSERT INTO app_user (id, username, password_hash, profile, enabled) VALUES
('00000000-0000-0000-0000-000000000001', 'rh.demo@example.invalid', '$2a$10$NoqbWqVK.d/rrZbUpI9FAeIDqPKj8EOQsxvF42uHDZ.iinSvdTmNO', 'RH', TRUE),
('00000000-0000-0000-0000-000000000002', 'colaborador.demo@example.invalid', '$2a$10$NoqbWqVK.d/rrZbUpI9FAeIDqPKj8EOQsxvF42uHDZ.iinSvdTmNO', 'COLABORADOR', TRUE),
('00000000-0000-0000-0000-000000000003', 'estabelecimento.demo@example.invalid', '$2a$10$NoqbWqVK.d/rrZbUpI9FAeIDqPKj8EOQsxvF42uHDZ.iinSvdTmNO', 'ESTABELECIMENTO', TRUE),
('00000000-0000-0000-0000-000000000004', 'colaborador.outro@example.invalid', '$2a$10$NoqbWqVK.d/rrZbUpI9FAeIDqPKj8EOQsxvF42uHDZ.iinSvdTmNO', 'COLABORADOR', TRUE),
('00000000-0000-0000-0000-000000000005', 'estabelecimento.mercado@example.invalid', '$2a$10$NoqbWqVK.d/rrZbUpI9FAeIDqPKj8EOQsxvF42uHDZ.iinSvdTmNO', 'ESTABELECIMENTO', TRUE)
ON CONFLICT DO NOTHING;

INSERT INTO estabelecimento (id, categoria) VALUES
('00000000-0000-0000-0000-000000000003', 'REFEICAO'),
('00000000-0000-0000-0000-000000000005', 'ALIMENTACAO')
ON CONFLICT DO NOTHING;

INSERT INTO carteira (id, colaborador_id, categoria) VALUES
('10000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002', 'REFEICAO'),
('10000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000002', 'ALIMENTACAO')
ON CONFLICT DO NOTHING;
