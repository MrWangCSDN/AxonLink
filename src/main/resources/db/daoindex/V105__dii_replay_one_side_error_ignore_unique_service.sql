ALTER TABLE dii_replay_one_side_error_code_ignore
    DROP INDEX uk_replay_one_side_error_category_owner_code,
    ADD UNIQUE KEY uk_replay_one_side_error_category_owner_service_code
        (category, ownership, service_code, error_code);
