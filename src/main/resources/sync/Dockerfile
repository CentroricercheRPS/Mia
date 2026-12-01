# Mia's sync helper: no network, no secrets. Copies data between host folders and agent volumes.
FROM alpine:3.20
RUN apk add --no-cache rsync git diffutils coreutils findutils bash
COPY mia-sync.sh /usr/local/bin/mia-sync
# safe.directory in a config file, not only with -c: for a local fetch (git fetch /host) git starts upload-pack
# on the host repository with GIT_CONFIG_PARAMETERS cleared, and on Linux the bind-mounted repository belongs
# to the host user, not to root ("detected dubious ownership"). The script ignores the system config
# (GIT_CONFIG_NOSYSTEM) and points GIT_CONFIG_GLOBAL at this file, which upload-pack inherits.
RUN chmod 755 /usr/local/bin/mia-sync && mkdir -p /tmp/empty \
 && git config --file /etc/mia-sync.gitconfig --add safe.directory '*' \
 && chmod 644 /etc/mia-sync.gitconfig
ENTRYPOINT ["/usr/local/bin/mia-sync"]
