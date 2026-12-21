#!/bin/sh
set -eu
umask 077
: "${MYSQL_DATABASE:?Set MYSQL_DATABASE}" "${MYSQL_ROOT_PASSWORD:?Set MYSQL_ROOT_PASSWORD}" "${MYSQL_REPLICATION_PASSWORD:?Set MYSQL_REPLICATION_PASSWORD}" "${MYSQL_REPLICA_PASSWORD:?Set MYSQL_REPLICA_PASSWORD}"
case "$MYSQL_DATABASE" in ''|*[!a-zA-Z0-9_]*) echo 'Database name must contain only letters, digits and underscores' >&2; exit 1;; esac
export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"
if [ -n "$(mysql -hmysql-replica -uroot -N -e 'SHOW REPLICA STATUS')" ]; then
  echo 'Replica already configured; preserving its replication position.'
  exit 0
fi
tables=$(mysql -hmysql-replica -uroot -N -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$MYSQL_DATABASE'")
if [ "$tables" != 0 ]; then echo 'Refusing to overwrite a populated, unconfigured replica.' >&2; exit 1; fi
dump=$(mktemp /tmp/kiravideo-replica.XXXXXX)
trap 'rm -f "$dump"' EXIT HUP INT TERM
mysqldump -hmysql-primary -uroot --single-transaction --set-gtid-purged=ON --no-tablespaces --databases "$MYSQL_DATABASE" > "$dump"
mysql -hmysql-replica -uroot < "$dump"
repl=$(printf '%s' "$MYSQL_REPLICATION_PASSWORD" | od -An -v -tx1 | tr -d ' \n')
reader=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | od -An -v -tx1 | tr -d ' \n')
mysql -hmysql-replica -uroot <<SQL
SET SESSION sql_log_bin=0;
SET SESSION sql_mode=REPLACE(@@sql_mode, 'NO_BACKSLASH_ESCAPES', '');
SET @reader_password = CONVERT(UNHEX('$reader') USING utf8mb4);
SET @create_reader = CONCAT('CREATE USER IF NOT EXISTS ''kiravideo_read''@''%'' IDENTIFIED BY ', QUOTE(@reader_password));
PREPARE stmt FROM @create_reader; EXECUTE stmt; DEALLOCATE PREPARE stmt;
GRANT SELECT ON \`$MYSQL_DATABASE\`.* TO 'kiravideo_read'@'%';
SET @repl_password = CONVERT(UNHEX('$repl') USING utf8mb4);
SET @source = CONCAT('CHANGE REPLICATION SOURCE TO SOURCE_HOST=''mysql-primary'', SOURCE_USER=''replicator'', SOURCE_PASSWORD=', QUOTE(@repl_password), ', SOURCE_AUTO_POSITION=1, SOURCE_SSL=1');
PREPARE stmt FROM @source; EXECUTE stmt; DEALLOCATE PREPARE stmt;
START REPLICA;
SET PERSIST super_read_only=ON;
SQL
echo 'Replica initialized using GTID; read-only credentials created.'
