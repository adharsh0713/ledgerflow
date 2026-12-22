-- Non-superuser application role for integration tests.
-- The Testcontainers bootstrap user (POSTGRES_USER) is a superuser and
-- superusers bypass Row-Level Security even with FORCE, so connecting
-- the app as that user would never actually test RLS. Flyway still
-- migrates as the bootstrap/owner user; the app datasource connects
-- as this NOSUPERUSER NOBYPASSRLS role, matching the intended
-- production posture. Default privileges cover tables Flyway creates
-- after this init script runs.
CREATE ROLE ledgerflow_app LOGIN PASSWORD 'ledgerflow_app'
    NOSUPERUSER NOBYPASSRLS;
GRANT USAGE ON SCHEMA public TO ledgerflow_app;
ALTER DEFAULT PRIVILEGES FOR ROLE ledgerflow IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ledgerflow_app;
