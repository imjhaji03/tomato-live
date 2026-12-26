#!/bin/bash
set -eu
psql --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --set ON_ERROR_STOP=1 <<'SQL'
\getenv app_user DB_USER
\getenv app_password DB_PASSWORD
CREATE ROLE :"app_user" LOGIN PASSWORD :'app_password';
CREATE SCHEMA tomato AUTHORIZATION :"app_user";
ALTER ROLE :"app_user" SET search_path = tomato, public;
SQL
