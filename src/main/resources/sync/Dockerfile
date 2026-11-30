# Mia's sync helper: no network, no secrets. Copies data between host folders and agent volumes.
FROM alpine:3.20
RUN apk add --no-cache rsync git diffutils coreutils findutils bash
COPY mia-sync.sh /usr/local/bin/mia-sync
RUN chmod 755 /usr/local/bin/mia-sync && mkdir -p /tmp/empty
ENTRYPOINT ["/usr/local/bin/mia-sync"]
