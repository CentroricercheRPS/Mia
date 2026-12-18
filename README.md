# Mia

A project manager for coding agents running in **isolated environments**. Each project has its own folder; you
choose which host folders to import and which agent path to bind each one to. When a session starts, the folders are
copied with **rsync** into the agent's volumes; when it ends you **review the commits** (with an editable message)
**and the files**, and only what you approve goes back to the host.

The harness is your choice (Claude Code, Codex, opencode, Aider, Qwen Code, Crush, Freebuff, DeepSeek Harness,
Antigravity CLI, Grok Build, Kimi Code CLI or your own) and lives in a separate volume: you install, update or
switch it without rebuilding the image. For each project you choose the network mode:
**allowlist** or **open with domain logging**.

```
 HOST                                    │  "sandbox" NETWORK (internal, no Internet)
                                         │
 C:\projects\app ──rsync (start)──────▶  │  ┌──────────────────┐     ┌───────────────┐
        ▲                                │  │ agent (user mia, │────▶│ proxy (Squid) │──▶ Internet
        └──review + rsync (end)───────── │  │ UID 10001)       │     │ allowlist     │    (allowlist or
                                         │  │ /workspace/app ◀─┼ vol │ or open+log   │     open, always
 ~/.mia/projects/<p>  (config, state)    │  │ /opt/harness :ro │     └───────────────┘     logged)
                                         │  └──────────────────┘
```

## Requirements

- Docker Desktop (Windows/macOS) or Docker Engine with **Compose v2** (Linux, and on Windows inside WSL 2: see
  [Windows](#windows)).
  If the PATH contains an old docker client without `docker compose`, Mia uses the Docker Desktop one;
  alternatively set `MIA_DOCKER` to the path of the executable.
- git on the host (to bring back the agent's commits).
- JDK 21+ to run Mia. A newer JDK is fine for building.
- A real terminal. Windows Terminal works in text mode; WezTerm, kitty and Ghostty show Billionaire's graphics.

## Build

Billionaire, the TUI library, is published on GitHub Packages, which requires a token even for reading. Put the
credentials in `~/.gradle/gradle.properties`, **not in the repository**:

```properties
gh_user=<GitHub user>
gh_token=<token with read:packages>
```

Then:

```powershell
./gradlew installDist
```

```powershell
build/install/mia/bin/mia
```

Alternatively, with a local copy of the Billionaire sources: `./gradlew installDist -Pmia.billionaireDir=../billionaire`.

Or let `./mia.sh` do both (Linux, macOS, Git Bash): it builds only when the sources changed since the last build
(`--rebuild` forces it), picks a JDK 21+ (`JAVA_HOME`, the `java` on the PATH, or the newest in `~/.jdks` or
`/usr/lib/jvm`) and passes its arguments to Mia, e.g. `./mia.sh status demo`.

## Windows

Mia on Windows has two modes:

- **Text mode**: Mia, the harnesses and the containers run inside **WSL 2**, with Docker Engine installed in the
  distro. Docker Desktop is not needed. Described below.
- **Desktop mode**: Mia runs on Windows itself and the agent works as a separate, non-admin Windows user, in its own
  session, graphical apps included (Claude for Windows, Visual Studio, the app being built). Described below.

The mode is chosen per project in the wizard. Text-mode projects need Mia in WSL; desktop projects need Mia on Windows.

### Text mode (WSL 2)

1. **WSL 2 with a distro.** Once, from an elevated PowerShell:
   ```powershell
   wsl --install -d Ubuntu
   ```
   `wsl -l -v` must show version 2.
2. **systemd.** Recent Ubuntu images have it already. Otherwise, in the distro, put this in `/etc/wsl.conf`:
   ```ini
   [boot]
   systemd=true
   ```
   Then run `wsl --shutdown` from Windows.
3. **Docker Engine** with the Compose plugin, following the
   [Ubuntu instructions](https://docs.docker.com/engine/install/ubuntu/) (`docker-ce`, `docker-compose-plugin`).
   Then:
   ```bash
   sudo systemctl enable --now docker
   ```
   ```bash
   sudo usermod -aG docker $USER
   ```
   Reopen the shell after `usermod`. Being in the `docker` group is equivalent to root in the distro. Rootless Docker
   avoids that, and Diagnostics recognizes it.
4. **JDK 21+ and git** in the distro, for example `sudo apt install openjdk-21-jdk git`. Then build Mia as described
   above. `~/.gradle/gradle.properties` is the distro's own, not the Windows one.
5. **Repositories inside the distro**, for example `~/src/app`, **not** under `/mnt/c/...`. Mia reads every file of
   the project folders at each sync. Through WSL's bridge to the Windows drives that is slow, and file modes and line
   endings follow Windows; Mia warns when you add such a folder. From Windows, open the repositories as
   `\\wsl.localhost\Ubuntu\home\<you>\src\app`, or with VS Code's WSL extension.
6. **Run Mia** in a Windows Terminal tab of the distro.

Limit the memory of the WSL VM, which all containers share, in `%UserProfile%\.wslconfig`. Each project's own limits
still apply inside it.

```ini
[wsl2]
memory=12GB
processors=8
```

Diagnostics checks the WSL setup:

- the WSL version (WSL 1 cannot run Docker Engine);
- how to start Docker if it is not reachable;
- whether Docker comes from Docker Desktop's WSL integration (that works too);
- projects whose folders are on a Windows drive.

The agent's containers do not see the Windows drives: the sync helper mounts only the project folders.

### Desktop mode (separate Windows user)

The agent's tools run as a local Windows user, `mia-agent` by default, in that user's own session. Each project
folder is copied into `C:\mia-agent\<project>\<folder>`; you switch user, work there with any tool, switch back, and
review the changes in Mia as in text mode.

**Setup, once:**

1. **The user.** Creating a local user needs an administrator. Diagnostics → **Agent user** → *Script to create
   mia-agent* writes `mia-desktop-setup.ps1`. An administrator runs it once in an elevated PowerShell. It creates a
   standard local account, with no admin rights and no domain credentials.
2. **Its profile.** Log in once as `mia-agent` (Switch user), so Windows creates its profile. Install there the tools
   the agent needs (Claude for Windows, an IDE, SDKs) and log in to them as that user.
3. **Its password in Mia.** Diagnostics → **Agent user** → *Save the password*. Mia stores it encrypted with DPAPI, so
   only your Windows account can read it. Mia uses it to run its helper as `mia-agent`.
4. **The project.** In the wizard, choose *Separate Windows user*.

**How a session goes:**

1. Mia checks what `mia-agent` can reach. A session does not start if it can read your profile, Mia's data or the
   project's host folders.
2. Mia copies the host folders into the agent's folders, as in text mode: excludes and `.gitignore` apply, and `.git`
   arrives without credentials.
3. Switch user (Ctrl+Alt+Del or Win+L → Switch user) to `mia-agent` and work in its folders. Your session stays open
   and locked, and the agent's session cannot see your windows, keystrokes or clipboard.
4. Switch back and open **Review the changes**. Nothing reaches your folders without it.

**What protects you.** Mia never reads, writes or runs git in the agent's folders itself. Everything there goes through
a small helper that runs **as `mia-agent`**. A link, a junction or a git setting planted by the agent therefore only
ever acts with the agent's rights. The root `C:\mia-agent` belongs to you, and `mia-agent` can only read it, so it
cannot change the helper. Each project folder in it is writable by `mia-agent`.

**What it does not protect:**

- **The network.** `mia-agent` reaches Internet and any intranet service that does not ask for credentials, with no
  proxy and no log.
- **`localhost`.** It is shared between the two sessions. A web server the agent starts is reachable from your
  session, and the agent could take a port one of your programs uses. Open the agent's pages with a browser started as
  `mia-agent`, not with your own: in your browser its JavaScript would run with your intranet sign-ins.
- **Folders every user can open.** By default, folders created directly under `C:\` give *Authenticated Users* modify
  rights. If the project's host folders are there, `mia-agent` can read and change them directly, and Mia refuses to
  start the session. Keep the repositories in your profile, or remove that access:
  ```powershell
  icacls "C:\path\to\repo" /inheritance:d /remove:g *S-1-5-11 *S-1-5-32-545
  ```
  Diagnostics also lists folders on the PATH that every user can write: the agent could leave programs there that you
  would then run.

**Requirements:**

- the *Secondary Logon* service (`seclogon`), which starts processes as another user;
- Git for Windows installed for all users, in Program Files;
- PowerShell 5.1, which ships with Windows.

Diagnostics checks the service, the password, and what `mia-agent` can read and write.

## Usage

`mia` opens the TUI:

1. **New project.** The wizard asks for: name, folders to import (host → agent, `.git` handling, exclusions),
   stacks (detected from the folders), default harness, network, resources and an optional company repository mirror.
2. **Harnesses → Install** (home screen). Each harness is installed into the `mia-harness` volume by an ephemeral
   container that can reach only the installation domains. Versions are global: each harness has one active
   version, used by every project from its next session (Update, Use and Rollback change it for all of them).
3. **Start session.** You pick the harness for this session (the last one used comes first, or a shell only); it can
   differ from session to session, the work in the volumes does not depend on it. With the same harness as the last
   session you also choose **New conversation** or **Continue** (see below). For a new conversation Mia syncs to the
   agent (with any conflicts for you to resolve); Continue and a shell only skip the sync. Then it builds, starts and
   verifies the sandbox. Finally it opens the harness in the
   terminal.
4. When you exit the harness, Mia reopens the **review**:
   - **commits**: accept, with an editable message, or reject or defer. You are the author of the imported
     commits, and each one gets `Co-Authored-By: <model> <noreply@company>` for the model the harness uses (see
     **Harnesses → Model**; if none is declared yet, Mia asks before applying);
   - uncommitted **files**: apply, discard, defer or, for conflicts, keep both versions (`<file>.agent`). "Executable"
     files (build, CI, IDE, scripts) are highlighted;
   - deletions must be confirmed separately.

   You can also review **while the agent works**, as often as you like: open Mia in another terminal and press
   **Review** on the project. The review works on a picture of the agent's changes taken when it opens: the diff
   you see is exactly what reaches the host, and what the agent writes meanwhile comes at the next review. Only one
   review runs at a time per project. The review after you exit the harness is the same, and at the end it also
   offers to stop the containers.

Direct commands: `mia start <p>`, `mia finish <p>`, `mia shell <p>`, `mia status <p>`, `mia regen <p>`,
`mia list`, `mia doctor`.

## How sync works

- For each folder Mia keeps a **manifest** (file hashes at the last sync) and does a three-way comparison of the
  base, the host and the agent.
- **At start** only the files changed on the host reach the agent. Agent changes never brought back stay there;
  files changed on both sides become conflicts, and you choose.
- **At the review** only the files changed by the agent are proposed. With git, files touched by the commits under
  review are reviewed as those commits; every other change is proposed as a file. That includes what the agent undid
  without a commit after an earlier review had brought it to the host (a removed untracked file, a `git checkout`):
  the review proposes deleting or restoring it, so the host is not left with the old version.
- **Git**: `.git` enters the agent, stripped of credential helpers, credentials in URLs, `fsmonitor`, hook paths,
  filters and includes. `.git` never goes back to the host. Commits arrive as a **bundle** (data only) and are
  applied with `cherry-pick` by the host's git. A non-active branch is updated in a temporary worktree, without
  touching your working copy. If you have staged changes, Mia stops.
- Whatever you defer stays pending in the agent and shows up again at the next review.

### New conversation or continue

The agent's memory (the harness conversation) and its repository must agree, so the two never mix:

- **New conversation** (always after a change of harness): the sync above runs, and the
  agent's repository is cleaned of what would contradict the host's history: Mia's imported refs, the reflog and
  the commits no longer reachable (those rewritten when brought back to the host, with your message and authorship).
  Branches with pending work and the stash are kept.
- **Continue** (offered when the harness is the one of the last session and nothing was synced into the agent
  since): no sync at all, the agent finds its repository exactly as it left it and the harness resumes its last
  conversation (`resumeArgs` in the descriptor: `--continue` for Claude Code, `resume --last` for Codex,
  `--restore-chat-history` for Aider; a harness without them opens as usual, and you resume the conversation from
  inside it). Mia first tells you how many files changed on the
  host since the last sync: the agent does not see them, they reach it with the next new conversation, and files
  changed on both sides are reviewed at the end as usual. Commits you rejected are still in the agent's history:
  new commits built on them will not apply at the review.
- **Shell only** touches nothing by default: no sync, and the conversation a later session can continue stays as it
  is. If the host changed, Mia tells you how many files and offers **Sync first**, which counts as a sync in: the next
  session starts a new conversation.

## Security: what is fixed

These invariants are built into the generator and do not depend on configuration:

- the agent is on an `internal` network and the proxy is the only way out, in both modes; the proxy exposes no
  ports and always logs every request;
- user `mia` with UID 10001, no sudo and no capabilities, with `no-new-privileges` and no `docker.sock`;
- no host folder is mounted into the agent: volumes only. The generated configuration is not visible to the agent;
- harness (`/opt/harness`) and harness policy (e.g. `/etc/claude-code/managed-settings.json`) are read-only. The
  policy, the stack settings and the verification script live in the project's `mia-<p>-conf` volume, filled by
  Mia at every start, root-owned and mounted read-only; the image only holds links to them;
- the harness installer has its own network and proxy, limited to the installation domains, and cannot see the
  project volumes. The npm or PyPI registry needed to install the harness does not end up in the agent's allowlist;
- the sync helper runs without network and writes to the host only while applying approved changes;
- typical secrets (`.env*`, keys, keystores, `.npmrc`, `.netrc`…) are excluded from sync and denied for reading by
  the harness policy, where the harness supports it.

The verification script (`/usr/local/lib/mia/verify-sandbox.sh`) checks all of this at every start. With the open
network it also checks that requests end up in the log.

## Network

- **Allowlist**: only `CONNECT` on port 443 to the domains of the harness, of the chosen stacks and the ones you add.
  For `github.com` and other upload-capable services Mia asks for explicit confirmation.
- **Open with logging**: all HTTP and HTTPS traffic passes, on any port. The **domain report** shows what the agent
  contacted (requests, bytes, denials) and lets you **promote** domains to the allowlist, so you can switch back to
  allowlist mode knowing what is really needed.
- In both modes, protocols that do not go through an HTTP proxy (git over ssh, raw TCP) do not work.

### GitHub Packages

GitHub Packages needs a token even to read, and anything the agent runs could read a token placed in the sandbox.
List the repositories in the project (wizard, **Network** tab: one `OWNER/REPO` per line, optionally followed by
the Maven repository id used in the pom) and the agent downloads them through a **gateway** instead:

- The gateway is a small nginx service on the project's internal network. It forwards **reads** (GET/HEAD) of the
  listed repositories to `maven.pkg.github.com`, adding the token; anything else gets 403, uploads included. It also
  follows GitHub's redirects to the download servers itself, so no other domain is opened.
- The token comes from your own `~/.gradle/gradle.properties` (or `$GRADLE_USER_HOME`): Mia reads only
  `gh_user` and `gh_token` (other names: `userProperty` / `tokenProperty` in `project.yaml`), or `GITHUB_ACTOR` /
  `GITHUB_TOKEN`. Nothing else in that file leaves the host. While a session runs, the two values sit in
  `~/.mia/projects/<p>/run/github-packages` (readable only by you), mounted as a compose secret in the gateway
  alone; the file is emptied when the session stops. The agent never gets the token, nor your `gradle.properties`.
- Gradle is routed by an init script (`~/.gradle/init.d/mia-packages.gradle` in the agent) that points every
  `https://maven.pkg.github.com/...` repository to the gateway; Maven by a mirror for the listed repository ids
  (`github` by default for a single repository). The project's own files are not changed.
- **Test token** on the project screen checks from the host that GitHub accepts the credentials; **Packages log**
  shows what the agent downloaded. Verify checks that the agent has no secrets, that the gateway refuses other
  repositories and uploads, and warns if `maven.pkg.github.com` is also in the allowlist.

What it does not cover: through the gateway the agent can read everything the token reaches **in the listed
repositories**. Prefer a token of a machine user with only `read:packages`. npm packages and desktop mode are not
supported yet.

## What the agent has

There is **one agent image** for all projects: Ubuntu 24.04 with the tools a development agent reaches for (bash,
git and git-lfs, curl and wget through the proxy, ripgrep, fd, jq, tree, patch, zip/unzip/xz/zstd, a C toolchain
for native modules and wheels, **Python 3** with venv and pip, sqlite3, shellcheck, nano and vim) and **every
toolchain** at its default version. The user is `mia`, with a disk-backed `/tmp`. It is large (a few GB) but
built once and shared.

Choosing a stack for a project does not change what is installed: it opens the stack's registries in the
allowlist and adds its caches, environment, sync excludes and review rules. Choosing a version other than the
default (or a harness that needs one, or a different UID) builds a variant of the image, shared by the projects
that make the same choice.

| Stack | In the image (default version first) | Registries opened by the stack |
|---|---|---|
| Java | JDK 17, 21 and 25 together (21 is the default), Maven | Maven Central, Gradle |
| Node.js | Node (22/24/20), npm, corepack (pnpm, yarn) | npm |
| Python | uv (Python 3 is always there) | PyPI |
| Go | Go (1.24/1.23) | Go proxy and checksum DB |
| .NET | .NET SDK (8.0/9.0) | NuGet |
| Browser | headless Chromium via Playwright | none |

Without a stack its tools still run, but they cannot download anything: `pip install` needs the Python stack,
`npm install` the Node stack, and so on (or a company mirror).

All three LTS JDKs are in `/usr/lib/jvm/temurin-<version>` and declared to Gradle
(`org.gradle.java.installations.paths`) and Maven (`~/.m2/toolchains.xml`), so `toolchain` directives find them
without downloading anything. The Java stack version only picks the default `JAVA_HOME`.

### What survives a session

- **Kept** (volumes): the imported folders with every change, commit and branch of the agent, even when you leave
  the review without applying anything; the stack caches (Maven, Gradle with its wrappers and JDKs, npm, pip, uv,
  Go, NuGet); the harness login (shared) and the project's conversations.
- **Lost when the container is removed or recreated**: whatever the agent installed elsewhere (`~/.local`,
  `~/.cargo`, edits to `~/.bashrc`, tools downloaded by hand). The container is removed when you answer **Stop**
  at the end of the review (or stop the project), and recreated when the image or the configuration changes.
  **Leave running** keeps it. `/tmp` is emptied at every start.

### Several Mia instances

Different projects can run at the same time, each in its own Mia. On the same project, the Mia that started a
session holds a lock (`~/.mia/projects/<p>/session.lock`, an OS file lock released when that Mia exits, even if
it crashes) from **Start session** to the end of the review. Meanwhile another Mia can open a **Shell** in the
running agent (or `mia shell <p>`), but not start a session, open the review, stop, edit or delete the project.

## Browser

The **browser** stack gives the agent a headless Chromium, installed with Playwright when the image is built
(`chromium` on the PATH, `require('playwright')` works without installing it, `PUPPETEER_EXECUTABLE_PATH` and
`CHROME_PATH` point to it). It raises `/dev/shm` to 1 GB.

- Headless only: a visible browser would need a port open towards the host, which Mia never opens. The agent
  shows you what it saw through screenshots or reports saved in the project, which come back with the review.
- Chrome runs with `--no-sandbox`: its sandbox needs user namespaces or setuid, both unavailable in the container.
  The container is the boundary.
- A local dev server (`localhost`) works in both network modes. External sites follow the allowlist; to browse
  freely use the open network, and every site visited ends up in the domain report.
- Choose the stack version matching the project's `@playwright/test`: each Playwright version expects its own
  Chromium build, and the agent cannot download another one.

## Harness

A project does not own a harness: it only remembers the last one used, proposed at the next start. The active
version of each harness is in `~/.mia/config.yaml` (`harnessVersions`); project files of earlier Mia versions that
pinned a version are moved there on first run (the most recently saved project wins). Switching harness recreates
the container at the next start, with the network domains, policy and state volume of the new one.

The harness state volume (`mia-hstate-<harness>`, mounted on `stateDir`) holds the login and is shared by every
project. Conversations are not: each path listed in the descriptor's `sessions` (for Claude Code `projects/`,
`history.jsonl` and the other per-session folders) is a link into the project's own volume `mia-<p>-sessions`, so an
agent cannot read the conversations of another project, which contain its code. Mia checks the links at every
start. Whatever it finds in their place (conversations of earlier Mia versions, shared by every project, or a link
the harness replaced) goes to `.mia-archive/<time>/` in the state volume, owned by root with mode 700: the agent
cannot read it. To look at it or delete it:
`docker run --rm -v mia-hstate-claude-code:/s alpine ls -R /s/.mia-archive` (or `rm -rf /s/.mia-archive`).
Harnesses with no `sessions` in their descriptor (their layout is not known yet) keep everything in the shared volume;
Aider keeps its history in the working folder, which belongs to the project anyway.

Installing does not involve any project: the installer runs from `~/.mia/installer`, with its own network and a proxy
limited to the installation domains. **Harnesses → Mirror** sets the company npm/PyPI registry used for installs
(`harnessMirror` in `config.yaml`; on the first run it is taken from the most recent project that had a mirror).

**Harnesses → Model** declares the model a harness is using. Commits imported from the agent then get
`Co-Authored-By: <model> <email>` (in `harnessModels` in `config.yaml`), credited to the harness used last in the
project. The model must be declared: if it is not, Mia asks for it when a session starts with that harness, and
again before applying commits. Claude Code adds its own line, so it has no model (`ownCoAuthor: true`); a line
already crediting the same address is not added twice. Shell-only sessions credit no model. In desktop mode the
model is declared per project (`model` in its file), chosen from every family.

Each harness lists the **model families** it can use (`modelFamilies`, e.g. agy: `[gemini, claude, gpt]`). The
models of each family are listed in `src/main/resources/harnesses/models.txt`, part of the sources like the
descriptors: new models are added there, and reach users with the next Mia build.

```
[claude] noreply@anthropic.com      # a family and the email of all its models
Claude Opus 5.5
Claude Sonnet 5.5
[gpt] noreply@openai.com
GPT-5.1
My Model <noreply@example.com>      # a model with its own email
```

The built-in YAML descriptors are in `src/main/resources/harnesses/`. To add one, put a file in
`~/.mia/harnesses/<name>.yaml`:

```yaml
name: my-agent
install:
  method: binary            # npm | pip | binary | script
  url: "https://example.com/my-agent-{version}-linux-x64"
  sha256: { "1.4.2": "…" }  # required for binaries (or sha256Url)
bin: [my-agent]
installDomains: [example.com]
runtimeDomains: [api.example.com]
stateDir: /home/mia/.my-agent
sessions: [sessions/, history.jsonl]   # per-project data inside stateDir ("/" = directory)
resumeArgs: [--continue]              # resumes the last conversation (only if it is per project)
minVersion: "2.0.0"                   # optional: older versions belong to a package it no longer installs
modelFamilies: [claude, gpt]          # families in models.txt, for Harnesses → Model (Co-Authored-By)
```

## What Mia does NOT cover

- **Data leaving towards allowed domains**: the proxy filters by domain name; it does not read HTTPS content.
- **DNS**: if verification reports that DNS resolves external names, exfiltration via DNS queries is theoretically
  possible.
- **Shared caches**: the dependency caches (Maven, Gradle, npm, pip, Go, NuGet) are shared by all projects. An agent
  can alter a cached artifact or Gradle distribution that another project's build then uses, since these tools do
  not re-check what is already in the cache. If a project handles untrusted input, clear the caches afterwards
  (see below).
- **Shared kernel**: a container is not a VM. For truly untrusted input, run Mia in a dedicated VM.
- **What you approve**: the sandbox protects you while the agent works. What you accept at the end of the session
  lands on the host and may eventually be executed (build, CI): at that point, your review is the protection.

## What Mia creates, and how to remove it

| Object | Name | Scope |
|---|---|---|
| Agent working copy | volume `mia-<p>-f-<folder>` | project |
| Project configuration | volume `mia-<p>-conf` | project |
| Agent /tmp (on disk, emptied at every start) | volume `mia-<p>-tmp` | project |
| Proxy log | volume `mia-<p>-proxylog` | project |
| Containers, networks | compose project `mia-<p>` | project |
| Dependency caches | volumes `mia-cache-<x>` (`mia-cache-u<uid>-<x>` for a non-default UID) | shared |
| Harnesses | volume `mia-harness` | shared |
| Harness login and state | volumes `mia-hstate-<harness>` | shared |
| Harness conversations | volume `mia-<p>-sessions` | project |
| Agent image | `mia-agent:<hash>`: one for all, plus variants for non-default versions or UID | shared |
| Proxy and sync helper images | `mia-proxy:<hash>`, `mia-sync:<hash>` | shared; built only when the tag is missing, old tags removed |
| Configuration and state | `~/.mia` (or `MIA_HOME`) | all |
| Agent branches | `refs/remotes/agent/*` in the imported host repositories | project |

**Delete** in the TUI stops the project and removes its configuration and /tmp volumes, and optionally its working
copies, conversations and proxy log. Agent images no project uses any more are removed automatically; shared
volumes are kept.

**Clean up all** on the home screen removes everything Mia keeps in Docker: every project's containers and
networks, every Mia volume (working copies with their pending changes, conversations, harness logins, installed
harnesses, caches, proxy logs) and every Mia image. It asks twice, the second time for the word `delete`, and is
refused while another Mia runs a session. Projects and host folders stay: Mia forgets what the agents had, and the
next session copies the folders afresh (and reinstalls the harness).

To clear the shared caches: `docker volume ls -q | grep '^mia-cache-' | xargs -r docker volume rm`.
To remove everything (after bringing back any pending work), stop every project, then remove the `mia-` volumes,
images and networks, `~/.mia`, and in each host repository the `refs/remotes/agent/*` refs:

```sh
for d in ~/.mia/projects/*/; do docker compose -f "$d/generated/compose.yaml" -p "mia-$(basename "$d")" --profile install down --remove-orphans; done
docker volume ls -q | grep '^mia-' | xargs -r docker volume rm
docker images --format '{{.Repository}}:{{.Tag}}' | grep '^mia-' | xargs -r docker rmi
docker network ls --format '{{.Name}}' | grep '^mia-' | xargs -r docker network rm
rm -rf ~/.mia
git for-each-ref --format='%(refname)' refs/remotes/agent/ | xargs -r -n1 git update-ref -d   # in each repository
```

## Layout

```
src/main/kotlin/mia/
  Main.kt, Mia.kt        commands (Clikt) and services
  tui/                   Billionaire screens
  project/               project model and store (~/.mia/projects)
  gen/                   generator for Dockerfile, compose, Squid, policies, verification
  sync/                  manifest, three-way comparison, sync in/out, commit review
  harness/               descriptors, installer, versions
  stack/                 Java, Node, Python, Go, .NET
  network/               proxy log and domain report
  docker/, git/          docker compose, sync helper, host git
src/main/resources/      templates, sync helper, harness descriptors
```
