#!/bin/bash
set -euo pipefail
cd /data/scholar-demo-v1
umask 077
install -d -m700 private
if [[ -e private/runtime.env || -e private/admin-access.txt ]]; then
  echo 'Demo credential files already exist. Inspect before provisioning again.' >&2
  exit 1
fi
if [[ "$(mysql -BN -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='scholar_demo_v1'")" != 0 ]]; then
  echo 'Demo schema already exists. Inspect before provisioning again.' >&2
  exit 1
fi
database_password=$(openssl rand -hex 32)
admin_password=$(openssl rand -hex 18)
reviewer_password=$(openssl rand -hex 18)
mysql <<'SQL'
CREATE DATABASE scholar_demo_v1 CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
SQL
cat schema/V1__initialize_storage.sql schema/V4__catalog_relations.sql | mysql scholar_demo_v1
{
  printf "CREATE USER 'scholar_demo_v1'@'127.0.0.1' IDENTIFIED BY '%s' WITH MAX_USER_CONNECTIONS 24;\n" "$database_password"
  mysql -BN scholar_demo_v1 -e 'SHOW TABLES' |
    while read -r table; do
      [[ "$table" =~ ^asap_[a-z_]+$ ]]
      printf "GRANT SELECT, INSERT, UPDATE, DELETE ON scholar_demo_v1.%s TO 'scholar_demo_v1'@'127.0.0.1';\n" "$table"
    done
} | mysql
cat >private/runtime.env <<ENV
ASAP_DB_URL=jdbc:mysql://127.0.0.1:3306/scholar_demo_v1?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=8000
ASAP_DB_USER=scholar_demo_v1
ASAP_DB_PASSWORD=$database_password
ASAP_BOOTSTRAP_ADMIN=demo-admin
ASAP_BOOTSTRAP_PASSWORD=$admin_password
ASAP_BOOTSTRAP_REVIEWER=demo-reviewer
ASAP_BOOTSTRAP_REVIEWER_PASSWORD=$reviewer_password
ENV
printf 'demo-admin %s\ndemo-reviewer %s\n' "$admin_password" "$reviewer_password" >private/admin-access.txt
echo 'Isolated schema and workflow accounts prepared.'
