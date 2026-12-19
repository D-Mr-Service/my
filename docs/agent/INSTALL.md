# Agent configuration notes

The backend reads deployment secrets from environment variables. Do not put their values in YAML, source control, or support logs.

- `DB_PASSWORD`
- `REDIS_PASSWORD`
- `ELASTICSEARCH_PASSWORD`
- `RABBITMQ_PASSWORD`
- `PYTHON_DEV_PASSWORD`
- `PYTHON_DEPLOYMENT_PASSWORD`
- `AGENT_DATA_ENCRYPTION_KEY` (recommended independent key for checkpoint and sensitive-alias encryption)

During key migration, keep the old checkpoint/alias encryption key available through the legacy model-config/database-key configuration until old records have been migrated and restore-tested. New checkpoint and alias writes use `AGENT_DATA_ENCRYPTION_KEY`; decryption can fall back to the legacy key. Do not remove the legacy key until recovery tests establish that no retained records require it.

This increment does not migrate encrypted model-route, embedding, or network settings to the new keyring. A full deployment key rotation is therefore not yet supported. Operators must preserve existing keys and test restores before changing any production secret. No real services are required for local tests.
