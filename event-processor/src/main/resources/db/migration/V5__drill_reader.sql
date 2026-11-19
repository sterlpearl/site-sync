-- SPEC 7.1: a read-only role for the drills' cloud checks against RDS. It signs in with IAM
-- database authentication (rds_iam), so no password exists for it. rds_iam exists only on RDS,
-- so elsewhere (compose, tests) this does nothing.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'rds_iam') THEN
        RETURN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'drill_reader') THEN
        CREATE ROLE drill_reader LOGIN;
    END IF;
    GRANT rds_iam TO drill_reader;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO drill_reader', current_database());
    GRANT USAGE ON SCHEMA public TO drill_reader;
    GRANT SELECT ON ALL TABLES IN SCHEMA public TO drill_reader;
    -- Tables and views from later migrations, created by the same owner.
    ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO drill_reader;
END
$$;
