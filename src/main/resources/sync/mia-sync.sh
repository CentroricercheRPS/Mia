#!/usr/bin/env bash
# Commands of Mia's helper container. All file lists arrive on stdin, NUL-separated.
# Output goes to stdout: the helper never writes to host folders, except "copy" to /host
# while applying changes approved by the user.
set -euo pipefail
# no system config; the only global config is the image's (safe.directory, see the Dockerfile)
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/etc/mia-sync.gitconfig HOME=/tmp
G() { git -c safe.directory='*' -c core.fsmonitor=false -c core.hooksPath=/dev/null "$@"; }

cmd="${1:-}"; shift || true
case "$cmd" in
  # manifest DIR FILTER MODE(rsync|git): prints "sha256<TAB>path" (symbolic links: L:target)
  manifest)
    dir="$1"; filter="$2"; mode="$3"
    [ -d "$dir" ] || exit 0
    cd "$dir"
    mkdir -p /tmp/empty
    if [ "$mode" = "git" ] && [ -e .git ]; then
      G ls-files -z --cached --others --exclude-standard \
        | rsync -rln --from0 --files-from=- --ignore-missing-args --out-format='%n' --filter="merge $filter" ./ /tmp/empty/
    else
      rsync -rln --out-format='%n' --filter="merge $filter" ./ /tmp/empty/
    fi | grep -v '/$' | grep -v '^\.$' | sort -u > /tmp/list || true
    : > /tmp/files0
    while IFS= read -r f; do
      if [ -L "$f" ]; then printf 'L:%s\t%s\n' "$(readlink "$f")" "$f"
      elif [ -f "$f" ]; then printf '%s\0' "$f" >> /tmp/files0
      fi
    done < /tmp/list
    xargs -0 -r sha256sum -- < /tmp/files0 | sed -E 's/^([0-9a-f]{64})  /\1\t/'
    ;;

  # copy SRC DST CHOWN(uid:gid|-) PERMS(keep|windows): copies the files listed on stdin (NUL)
  copy)
    src="$1"; dst="$2"; own="$3"; perms="$4"
    opts=(-rlt --from0 --files-from=- --ignore-missing-args --mkpath)
    if [ "$own" != "-" ]; then opts+=(--chown="$own"); fi
    if [ "$perms" = "windows" ]; then opts+=(--no-perms --chmod=Du=rwx,Dgo=rx,Fu=rw,Fgo=r); else opts+=(-p); fi
    rsync "${opts[@]}" "$src/" "$dst/"
    ;;

  # delete DIR: deletes the files listed on stdin (NUL) and any directories left empty
  delete)
    dir="$1"
    while IFS= read -r -d '' f; do
      case "$f" in /*|*..*) echo "path rejected: $f" >&2; continue;; esac
      rm -f -- "$dir/$f"
      d=$(dirname -- "$f")
      while [ "$d" != "." ] && rmdir -- "$dir/$d" 2>/dev/null; do d=$(dirname -- "$d"); done
    done
    ;;

  # chmodx DIR: makes the files listed on stdin (NUL) executable
  chmodx)
    dir="$1"
    while IFS= read -r -d '' f; do [ -f "$dir/$f" ] && chmod +x -- "$dir/$f" || true; done
    ;;

  # diff A B LABEL: unified diff of a file between two trees
  diff)
    a="$1"; b="$2"; label="$3"
    [ -e "$a" ] || a=/dev/null
    [ -e "$b" ] || b=/dev/null
    bin=0
    for x in "$a" "$b"; do if [ -s "$x" ] && ! grep -qI . "$x"; then bin=1; fi; done
    if [ "$bin" = 1 ]; then
      echo "(binary file: $(stat -c %s "$a" 2>/dev/null || echo 0) -> $(stat -c %s "$b" 2>/dev/null || echo 0) bytes)"
    else
      diff -u --label "host/$label" --label "agent/$label" "$a" "$b" || true
    fi
    ;;

  # init-volume DIR UID GID: prepares an empty volume for user mia
  init-volume)
    chown "$2:$3" "$1"; chmod 755 "$1"
    ;;

  # install-conf SRC DST: replaces the project configuration volume with SRC, root-owned and read-only for
  # everyone else. SRC/harness holds "name/version" of the harness to put on the PATH (empty: none).
  install-conf)
    src="$1"; dst="$2"
    find "$dst" -mindepth 1 -delete
    cp -R -- "$src/." "$dst/"
    rm -f -- "$dst/harness"
    h=$(head -n1 "$src/harness" 2>/dev/null || true)
    if [ -n "$h" ]; then
      case "$h" in */*/*|*..*|/*|*/) echo "invalid harness: $h" >&2; exit 2;; */*) ;; *) echo "invalid harness: $h" >&2; exit 2;; esac
      ln -s "/opt/harness/$h/bin" "$dst/harness-bin"
    fi
    chown -hR 0:0 "$dst"
    chmod -R u=rwX,go=rX "$dst"
    [ -f "$dst/usr/local/lib/mia/verify-sandbox.sh" ] && chmod 755 "$dst/usr/local/lib/mia/verify-sandbox.sh"
    chmod 755 "$dst"
    ;;

  # link-sessions STATE SESSIONS HARNESS UID GID ROOT: paths relative to the harness state on stdin (NUL; a trailing
  # "/" marks a directory). Each path in the shared STATE becomes a link to ROOT/HARNESS/path, where the agent mounts
  # the project's SESSIONS volume. Anything else already there (conversations from before, or a link the harness
  # replaced) goes to STATE/.mia-archive/<time>/, root-only: the agent cannot read it. Prints "archived <path>".
  link-sessions)
    state="$1"; sess="$2"; h="$3"; uid="$4"; gid="$5"; root="$6"
    case "$h" in */*|*..*|"") echo "invalid harness: $h" >&2; exit 2;; esac
    chown "$uid:$gid" "$sess"; chmod 700 "$sess"
    # This runs before the agent first mounts STATE: a volume that is no longer empty does not take its owner from
    # the image directory, so without this the harness could not write its own state (login, config, temp files).
    chown "$uid:$gid" "$state"; chmod u+rwx "$state"
    stamp=$(date -u +%Y%m%dT%H%M%SZ)
    # Both volumes are writable by the agent: no symbolic link in them is ever followed (a planted link would
    # make this root process chown or write elsewhere, e.g. into the archive).
    # mkdir -p under BASE without following links; directories it creates belong to the agent user
    mkown() {
      local base="$1" rel="$2" d=""
      local IFS=/
      for part in $rel; do
        d="${d:+$d/}$part"
        [ -L "$base/$d" ] && rm -f -- "$base/$d"
        if [ ! -d "$base/$d" ]; then rm -f -- "$base/$d"; mkdir -- "$base/$d"; chown -h "$uid:$gid" "$base/$d"; fi
      done
    }
    # the archive is trusted only if root created it (root-owned, mode 700); anything else is set aside
    archive() {
      local a="$state/.mia-archive"
      if [ -L "$a" ] || { [ -e "$a" ] && [ "$(stat -c %u:%a -- "$a")" != "0:700" ]; }; then mv -- "$a" "$a.untrusted-$stamp-$RANDOM"; fi
      [ -d "$a" ] || { mkdir -- "$a"; chown -h 0:0 "$a"; chmod 700 "$a"; }
      echo "$a"
    }
    mkown "$sess" "$h"
    while IFS= read -r -d '' rel; do
      case "$rel" in /*|*..*|"") echo "path rejected: $rel" >&2; continue;; esac
      p="${rel%/}"; parent=$(dirname -- "$p")
      [ "$parent" = "." ] || mkown "$sess/$h" "$parent"
      if [ "$rel" != "$p" ]; then mkown "$sess/$h" "$p"
      else
        t="$sess/$h/$p"
        { [ -L "$t" ] || { [ -e "$t" ] && [ ! -f "$t" ]; }; } && rm -rf -- "$t"
        if [ ! -e "$t" ]; then : > "$t"; chown -h "$uid:$gid" "$t"; chmod 600 "$t"; fi
      fi
      want="$root/$h/$p"; link="$state/$p"
      if [ -L "$link" ] && [ "$(readlink -- "$link")" = "$want" ]; then continue; fi
      if [ -e "$link" ] || [ -L "$link" ]; then
        arch=$(archive)
        mkdir -p -- "$arch/$stamp/$parent"
        mv -- "$link" "$arch/$stamp/$p"
        echo "archived $p"
      fi
      [ "$parent" = "." ] || mkown "$state" "$parent"
      ln -s -- "$want" "$link"
      chown -h "$uid:$gid" "$link"
    done
    ;;

  # clear-tmp DIR: empties the agent's /tmp volume and restores the usual /tmp permissions
  clear-tmp)
    find "$1" -mindepth 1 -delete
    chown 0:0 "$1"; chmod 1777 "$1"
    ;;

  # chown-git DIR UID GID
  chown-git)
    [ -e "$1/.git" ] && chown -R "$2:$3" "$1/.git" || true
    ;;

  # git DIR args...: git on the volume or the host folder, with no hooks or fsmonitor
  git)
    dir="$1"; shift
    G -C "$dir" "$@"
    ;;

  # sanitize-git DIR AUTOCRLF: removes credentials, host hooks and executable commands from the config
  sanitize-git)
    dir="$1"; crlf="${2:-}"
    cfg="$dir/.git/config"
    [ -f "$cfg" ] || exit 0
    for k in credential.helper core.fsmonitor core.hooksPath core.sshCommand core.askPass core.editor core.pager \
             diff.external gpg.program sequence.editor include.path; do
      G config --file "$cfg" --unset-all "$k" 2>/dev/null || true
    done
    # "git config --get-regexp" exits with 1 when nothing matches: with pipefail that would end the script
    # silently, so a lookup with no results counts as success
    for s in $( { G config --file "$cfg" --name-only --get-regexp '^(credential|includeif|filter|url)\.' 2>/dev/null || true; } | sed -E 's/\.[^.]+$//' | sort -u); do
      G config --file "$cfg" --remove-section "$s" 2>/dev/null || true
    done
    # credentials in remote URLs (https://user:token@host/...); none when the repository has no remotes
    { G config --file "$cfg" --get-regexp '^remote\..*\.(url|pushurl)$' 2>/dev/null || true; } | while read -r key url; do
      clean=$(printf '%s' "$url" | sed -E 's#^([a-z+]+://)[^/@]+@#\1#')
      if [ "$clean" != "$url" ]; then G config --file "$cfg" "$key" "$clean"; fi
    done
    [ -n "$crlf" ] && G config --file "$cfg" core.autocrlf "$crlf" || true
    ;;

  # ls-harness DIR: lists the installed harnesses ("name/version<TAB>date")
  ls-harness)
    for m in "$1"/*/*/.mia-installed; do
      [ -f "$m" ] || continue
      d=$(dirname -- "$m"); v=$(basename -- "$d"); n=$(basename -- "$(dirname -- "$d")")
      printf '%s/%s\t%s\n' "$n" "$v" "$(head -n1 "$m")"
    done
    ;;

  # rmtree DIR NAME VERSION: removes an installed version
  rmtree)
    case "$2$3" in */*|*..*|"") echo "invalid name" >&2; exit 2;; esac
    rm -rf -- "$1/$2/$3"
    rmdir -- "$1/$2" 2>/dev/null || true
    ;;

  # cat FILE: prints a file (e.g. the proxy log from a read-only volume)
  cat)
    [ -f "$1" ] && cat -- "$1" || true
    ;;

  *) echo "unknown command: $cmd" >&2; exit 2;;
esac
