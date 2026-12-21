#!/bin/sh
set -eu
umask 077
cd /data
: "${REDIS_PASSWORD:?Set REDIS_PASSWORD}" "${NODE_NAME:?Set NODE_NAME}"
# Redis quoted strings accept hex escapes, including quotes/backslashes in real passwords.
encoded=$(printf '%s' "$REDIS_PASSWORD" | od -An -v -tx1 | awk '{for(i=1;i<=NF;i++)printf "%s%s","\\x",$i}')
if [ ! -s redis.conf ]; then
  printf 'bind 0.0.0.0\nprotected-mode yes\nport 6379\nappendonly yes\ndir /data\n' > redis.conf
  printf 'replica-announce-ip %s\nreplica-announce-port 6379\n' "$NODE_NAME" >> redis.conf
  if [ -n "${INITIAL_PRIMARY:-}" ]; then printf 'replicaof %s 6379\n' "$INITIAL_PRIMARY" >> redis.conf; fi
fi
# Preserve Sentinel's rewritten role on restart; rotate the supplied password without overwriting the role.
sed -i '/^requirepass /d;/^masterauth /d;/^maxmemory /d;/^maxmemory-policy /d;/^min-replicas-to-write /d;/^min-replicas-max-lag /d' redis.conf
printf 'requirepass "%s"\nmasterauth "%s"\n' "$encoded" "$encoded" >> redis.conf
printf 'maxmemory 128mb\nmaxmemory-policy %s\nmin-replicas-to-write 1\nmin-replicas-max-lag 10\n' "${EVICTION_POLICY:-allkeys-lru}" >> redis.conf
exec redis-server /data/redis.conf
