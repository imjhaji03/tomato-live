-- The PostGIS image preinstalls this extension. Other clusters need a
-- privileged installer if the migration role cannot create extensions.
CREATE EXTENSION IF NOT EXISTS postgis WITH SCHEMA public;

-- Fail migration if the spatial library is missing or unusable.
SELECT public.postgis_full_version();
