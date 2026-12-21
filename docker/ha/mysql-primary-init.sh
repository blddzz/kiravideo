#!/bin/sh
(
set -eu
: "${MYSQL_REPLICATION_PASSWORD:?Set MYSQL_REPLICATION_PASSWORD}"
encoded=$(printf '%s' "$MYSQL_REPLICATION_PASSWORD" | od -An -v -tx1 | tr -d ' \n')
MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot <<SQL
SET SESSION sql_mode=REPLACE(@@sql_mode, 'NO_BACKSLASH_ESCAPES', '');
SET @replication_password = CONVERT(UNHEX('$encoded') USING utf8mb4);
SET @create_user = CONCAT('CREATE USER IF NOT EXISTS ''replicator''@''%'' IDENTIFIED BY ', QUOTE(@replication_password));
PREPARE stmt FROM @create_user;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
GRANT REPLICATION SLAVE ON *.* TO 'replicator'@'%';
SQL
)
