# Mia's sync helper: no network, no secrets. Copies data between host folders and agent volumes.
FROM alpine:3.20
RUN apk add --no-cache rsync git diffutils coreutils findutils bash
COPY mia-sync.sh /usr/local/bin/mia-sync
# safe.directory in the system config, not only with -c: for a local fetch (git fetch /host) git starts
# upload-pack on the host repository with GIT_CONFIG_PARAMETERS cleared, and on Linux the bind-mounted
# repository belongs to the host user, not to root ("detected dubious ownership").
RUN chmod 755 /usr/local/bin/mia-sync && mkdir -p /tmp/empty \
 && git config --system --add safe.directory '*'
ENTRYPOINT ["/usr/local/bin/mia-sync"]
