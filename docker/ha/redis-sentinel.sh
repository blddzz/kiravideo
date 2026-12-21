#!/bin/sh
set -eu
umask 077
cd /data
: "${REDIS_PASSWORD:?Set REDIS_PASSWORD}" "${NODE_NAME:?Set NODE_NAME}" "${MASTER_NAME:?Set MASTER_NAME}" "${INITIAL_PRIMARY:?Set INITIAL_PRIMARY}"
encoded=$(printf '%s' "$REDIS_PASSWORD" | od -An -v -tx1 | awk '{for(i=1;i<=NF;i++)printf "%s%s","\\x",$i}')
if [ ! -s sentinel.conf ]; then
  printf 'bind 0.0.0.0\nport 26379\ndir /data\nsentinel resolve-hostnames yes\nsentinel announce-hostnames yes\n' > sentinel.conf
  printf 'sentinel announce-ip %s\nsentinel announce-port 26379\n' "$NODE_NAME" >> sentinel.conf
  printf 'sentinel monitor %s %s 6379 2\n' "$MASTER_NAME" "$INITIAL_PRIMARY" >> sentinel.conf
  printf 'sentinel down-after-milliseconds %s 5000\nsentinel failover-timeout %s 30000\nsentinel parallel-syncs %s 1\n' "$MASTER_NAME" "$MASTER_NAME" "$MASTER_NAME" >> sentinel.conf
fi
sed -i '/^requirepass /d;/^sentinel auth-pass /d' sentinel.conf
printf 'requirepass "%s"\nsentinel auth-pass %s "%s"\n' "$encoded" "$MASTER_NAME" "$encoded" >> sentinel.conf
exec redis-server /data/sentinel.conf --sentinel
