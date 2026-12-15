package mia.gen

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import mia.core.MiaHome
import mia.harness.Domains
import mia.harness.HarnessRegistry
import mia.harness.InstallMethod
import mia.harness.Installer
import mia.project.FolderBinding
import mia.project.GlobalConfig
import mia.project.HarnessRef
import mia.project.NetworkConfig
import mia.project.NetworkMode
import mia.project.Project
import mia.project.ProjectStore
import mia.project.StackSelection
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GeneratorTest {
    private val home = MiaHome(Files.createTempDirectory("mia-home").toFile())
    private val registry = HarnessRegistry(home)
    private val gen = Generator(registry, GlobalConfig())

    private fun project(mode: NetworkMode = NetworkMode.Allowlist) = Project(
        name = "demo",
        folders = listOf(
            FolderBinding("app", "C:\\projects\\app", "/workspace/app"),
            FolderBinding("lib", "/home/u/lib", "/workspace/lib"),
        ),
        stacks = listOf(StackSelection("java", "21")),
        harness = HarnessRef("claude-code", "2.1.321"),
        network = NetworkConfig(mode, listOf("nexus.example.com")),
    )

    private fun yaml(text: String): YamlMap = Yaml.default.parseToYamlNode(text) as YamlMap
    private fun YamlMap.map(k: String) = get<YamlMap>(k)!!
    private fun YamlNode.strings(): List<String> = (this as YamlList).items.map { (it as YamlScalar).content }

    @Test
    fun `compose enforces the security invariants`() {
        val out = gen.generate(project()).files
        val c = yaml(out["compose.yaml"]!!)
        val services = c.map("services")
        val agent = services.map("agent")
        assertEquals(listOf("sandbox"), agent.get<YamlNode>("networks")!!.strings())
        assertEquals(listOf("ALL"), agent.get<YamlNode>("cap_drop")!!.strings())
        assertTrue(agent.get<YamlNode>("security_opt")!!.strings().contains("no-new-privileges:true"))
        assertTrue(agent.get<YamlNode>("ports") == null)

        // no host bind mounts in the agent: named volumes only
        val mounts = agent.get<YamlNode>("volumes")!!.strings()
        mounts.forEach { m -> assertFalse(m.startsWith(".") || m.startsWith("/") || m.contains(":\\"), "host mount in the agent: $m") }
        assertTrue("harness:/opt/harness:ro" in mounts)
        assertTrue("conf:/etc/mia/conf:ro" in mounts)
        assertTrue("tmp:/tmp" in mounts)
        assertTrue("folder-app:/workspace/app" in mounts)
        assertTrue("cache-m2:/home/mia/.m2/repository" in mounts)
        assertTrue(mounts.none { it.contains("docker.sock") })
        assertEquals("/workspace/app", agent.get<YamlScalar>("working_dir")!!.content)

        // shared caches and the configuration volume are external: compose down -v never removes them
        val vols = c.map("volumes")
        assertEquals("mia-cache-m2", vols.map("cache-m2").get<YamlScalar>("name")!!.content)
        assertEquals("true", vols.map("cache-m2").get<YamlScalar>("external")!!.content)
        assertEquals("mia-demo-conf", vols.map("conf").get<YamlScalar>("name")!!.content)
        assertEquals("true", vols.map("conf").get<YamlScalar>("external")!!.content)
        assertEquals("mia-demo-tmp", vols.map("tmp").get<YamlScalar>("name")!!.content)
        assertEquals("true", vols.map("tmp").get<YamlScalar>("external")!!.content)
        val otherUid = yaml(gen.generate(project().copy(agentUid = 10002, agentGid = 10002)).files["compose.yaml"]!!)
        assertEquals("mia-cache-u10002-m2", otherUid.map("volumes").map("cache-m2").get<YamlScalar>("name")!!.content)

        val nets = c.map("networks")
        assertEquals("true", nets.map("sandbox").get<YamlScalar>("internal")!!.content)
        assertEquals("true", nets.map("install").get<YamlScalar>("internal")!!.content)
        assertTrue(services.map("proxy").get<YamlNode>("ports") == null)
        // the installer does not see project volumes and is not on the agent network
        val inst = services.map("installer")
        assertEquals(listOf("harness:/opt/harness"), inst.get<YamlNode>("volumes")!!.strings())
        assertEquals(listOf("install"), inst.get<YamlNode>("networks")!!.strings())

        val env = agent.map("environment")
        assertEquals("http://proxy:3128", env.get<YamlScalar>("HTTPS_PROXY")!!.content)
        assertEquals("", env.get<YamlScalar>("SSH_AUTH_SOCK")!!.content)
        assertEquals("/home/mia/.claude", env.get<YamlScalar>("CLAUDE_CONFIG_DIR")!!.content)
    }

    @Test
    fun `dockerfile with user mia, read-only policy and harness`() {
        val out = gen.generate(project()).files
        val df = out["agent/Dockerfile"]!!
        assertTrue(df.contains("useradd -m -u 10001 -g 10001 -s /bin/bash mia"))
        assertTrue(df.contains("USER mia"))
        assertFalse(Regex("""install[^\n]*\bsudo\b""").containsMatchIn(df))
        assertTrue(df.contains("ln -sfn /etc/mia/conf/harness-bin /opt/mia/harness-bin"))
        assertTrue(df.contains("ln -sfn '/etc/mia/conf/etc/claude-code/managed-settings.json' '/etc/claude-code/managed-settings.json'"))
        assertTrue(df.contains("ln -sfn '/etc/mia/conf/home/mia/.m2/settings.xml' '/home/mia/.m2/settings.xml'"))
        assertFalse(df.contains("COPY files/") || df.contains("COPY --chown"), "the image holds no project files")
        assertTrue(df.contains("FROM eclipse-temurin:21-jdk-noble AS jdk"))
        // node is required by claude-code even if not chosen
        assertTrue(df.contains("FROM node:22-bookworm-slim AS node"))
        val policy = out["conf/etc/claude-code/managed-settings.json"]!!
        kotlinx.serialization.json.Json.parseToJsonElement(policy) // valid JSON
        assertTrue(policy.contains("\"Read(**/.env)\""))
        assertTrue(policy.contains("allowManagedHooksOnly"))
        assertNotNull(out["conf/home/mia/.m2/settings.xml"])
        assertNotNull(out["conf/usr/local/lib/mia/verify-sandbox.sh"])
        assertEquals("claude-code/2.1.321\n", out["conf/harness"])
        assertTrue(out.keys.none { it.startsWith("agent/files") })
    }

    @Test
    fun `proxy image is named by its Dockerfile and shared by every project`() {
        fun images(p: Project): List<String> {
            val services = yaml(gen.generate(p).files["compose.yaml"]!!).map("services")
            return listOf("proxy", "proxy-install").map { services.map(it).get<YamlScalar>("image")!!.content }
        }
        val base = images(project())
        assertEquals(listOf(Generator.PROXY_IMAGE, Generator.PROXY_IMAGE), base)
        assertTrue(Generator.PROXY_IMAGE.matches(Regex("mia-proxy:[0-9a-f]{12}")))
        assertEquals(base, images(project(NetworkMode.OpenLogged).copy(name = "other")))
    }

    @Test
    fun `agent image depends only on the toolchain`() {
        fun image(p: Project) = yaml(gen.generate(p).files["compose.yaml"]!!).map("services").map("agent").get<YamlScalar>("image")!!.content
        val base = image(project())
        assertTrue(base.matches(Regex("mia-agent:[0-9a-f]{12}")))
        val other = project().copy(
            name = "other",
            folders = listOf(FolderBinding("x", "/home/u/x", "/srv/x")),
            harness = HarnessRef("codex", "0.50.0"),
            network = NetworkConfig(NetworkMode.OpenLogged, emptyList()),
            mirror = mia.project.Mirror("https://nexus.example.com/maven/"),
        )
        assertEquals(base, image(other))
        assertEquals(base, gen.agentImage(other))
        assertFalse(base == image(project().copy(stacks = listOf(StackSelection("java", "17")))))
        assertFalse(base == image(project().copy(agentUid = 10002, agentGid = 10002)))

        // one image for everything: the stacks chosen at default versions do not change it
        val none = project().copy(stacks = emptyList(), harness = null)
        assertEquals(base, image(none))
        assertEquals(base, image(project().copy(stacks = mia.stack.StackRegistry.all.map { StackSelection(it.name) })))
        val df = gen.generate(none).files["agent/Dockerfile"]!!
        for (stage in listOf("eclipse-temurin:21-jdk-noble", "node:22-bookworm-slim", "golang:1.24-bookworm", "dotnet/sdk:8.0-noble")) {
            assertTrue(df.contains("FROM mcr.microsoft.com/$stage") || df.contains("FROM $stage"), "missing $stage")
        }
        assertTrue(df.contains("playwright install --with-deps chromium") && df.contains("'uv=="))
        // ...but not their registries: nothing opened in the allowlist without the stacks
        val allowed = gen.generate(none).files["proxy/allowed-domains.txt"]!!.lines()
        assertTrue(listOf("registry.npmjs.org", "pypi.org", "repo.maven.apache.org", "proxy.golang.org").none { it in allowed })
    }

    @Test
    fun `squid allowlist and open network`() {
        val allow = gen.generate(project()).files
        assertTrue(allow["proxy/squid.conf"]!!.contains("http_access allow CONNECT allowed_domains"))
        assertTrue(allow["proxy/squid.conf"]!!.contains("http_access deny CONNECT !SSL_ports"))
        val domains = allow["proxy/allowed-domains.txt"]!!.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(".anthropic.com" in domains)
        assertTrue("repo.maven.apache.org" in domains)
        assertTrue("nexus.example.com" in domains)
        assertFalse("registry.npmjs.org" in domains, "install domains must not end up in the agent allowlist")
        assertTrue("registry.npmjs.org" in allow["proxy/install-domains.txt"]!!)

        val open = gen.generate(project(NetworkMode.OpenLogged)).files
        val conf = open["proxy/squid.conf"]!!
        assertTrue(conf.contains("http_access allow sandbox_net"))
        assertFalse(conf.contains("allowed_domains"))
        assertTrue(conf.contains("access_log daemon:/var/log/squid/access.log mia"))
        // the installer stays on an allowlist even with the open network
        assertTrue(open["proxy/squid-install.conf"]!!.contains("http_access allow CONNECT allowed_domains"))
        assertTrue(open["conf/usr/local/lib/mia/verify-sandbox.sh"]!!.contains("MODE=\"open-logged\""))
    }

    @Test
    fun `verification script has no leftover placeholders`() {
        val s = gen.generate(project()).files["conf/usr/local/lib/mia/verify-sandbox.sh"]!!
        assertFalse(s.contains("@@"))
        assertTrue(s.contains("PROBE_INSTALL_ONLY=\"registry.npmjs.org\""))
    }

    @Test
    fun `harness not installed yet is neither on the PATH nor a sandbox failure`() {
        val installed = gen.generate(project()).files
        assertEquals("claude-code/2.1.321\n", installed["conf/harness"])
        assertTrue(installed["conf/usr/local/lib/mia/verify-sandbox.sh"]!!.contains("HARNESS_BIN=\"claude\""))

        val notInstalled = gen.generate(project().copy(harness = HarnessRef("claude-code", null))).files
        assertEquals("", notInstalled["conf/harness"])
        assertTrue(notInstalled["conf/usr/local/lib/mia/verify-sandbox.sh"]!!.contains("HARNESS_BIN=\"\""))
    }

    @Test
    fun `the harness version is global and the project only names the harness`() {
        val global = Generator(registry, GlobalConfig(harnessVersions = mapOf("claude-code" to "2.2.0", "codex" to "0.60.0")))
        val named = project().copy(harness = HarnessRef("claude-code", null))
        assertEquals("claude-code/2.2.0\n", global.generate(named).files["conf/harness"])
        // a version left in an old project file does not override the global one
        assertEquals("claude-code/2.2.0\n", global.generate(project()).files["conf/harness"])
        assertEquals("codex/0.60.0\n", global.generate(named.copy(harness = HarnessRef("codex"))).files["conf/harness"])
        // a harness never installed has no version
        assertEquals("", global.generate(named.copy(harness = HarnessRef("aider"))).files["conf/harness"])
        assertEquals("", global.generate(named.copy(harness = null)).files["conf/harness"])
    }

    @Test
    fun `the installer context needs no project folders`() {
        val installer = Project(name = "_installer", harness = HarnessRef("claude-code"), mirror = mia.project.Mirror("https://nexus.example/npm/"))
        val files = gen.generate(installer).files
        val services = yaml(files["compose.yaml"]!!).map("services")
        val env = services.map("installer").map("environment")
        assertEquals("https://nexus.example/npm/", env.get<YamlScalar>("NPM_CONFIG_REGISTRY")!!.content)
        assertTrue(files["proxy/install-domains.txt"]!!.contains("nexus.example"))
    }

    @Test
    fun `project validation`() {
        assertFailsWith<Exception> { ProjectStore.validate(project().copy(name = "Name With Spaces")) }
        assertFailsWith<Exception> { ProjectStore.validate(project().copy(folders = listOf(FolderBinding("x", "/a", "/opt/harness/x")))) }
        assertFailsWith<Exception> { ProjectStore.validate(project().copy(folders = listOf(FolderBinding("x", "/a", "relative")))) }
        assertFailsWith<Exception> { ProjectStore.validate(project().copy(agentUid = 0)) }
        ProjectStore.validate(project())
    }

    @Test
    fun `writes files and removes obsolete ones`() {
        val dir = Files.createTempDirectory("gen").toFile()
        val first = gen.generate(project()).writeTo(dir)
        assertTrue(first.contains("compose.yaml"))
        val noHarness = gen.generate(project().copy(harness = null)).writeTo(dir)
        assertTrue(noHarness.any { it.startsWith("-conf/etc/claude-code") })
        assertTrue(gen.generate(project().copy(harness = null)).writeTo(dir).isEmpty())
    }

    @Test
    fun `built-in descriptors are valid and install scripts`() {
        val all = registry.all().map { it.descriptor.name }
        assertEquals(listOf("claude-code", "codex", "opencode", "aider", "qwen-code", "crush", "freebuff", "deepseek-harness", "agy", "grok", "kimi-code"), all)
        val claude = registry.get("claude-code").descriptor
        assertEquals(InstallMethod.Npm, claude.install.method)
        val inst = Installer(Compose("demo", ProjectStore(home).paths("demo")))
        val npm = inst.script(claude, "2.1.321")
        assertTrue(npm.contains("npm install -g --no-fund --no-audit --prefix '/opt/harness/claude-code/2.1.321' '@anthropic-ai/claude-code@2.1.321'"))
        assertTrue(npm.contains("chmod -R a+rX,go-w"))
        val pip = inst.script(registry.get("aider").descriptor, "0.86.1")
        assertTrue(pip.contains("python3 -m venv '/opt/harness/aider/0.86.1'/venv"))
        assertTrue(pip.contains("'aider-chat==0.86.1'"))
        assertFailsWith<Exception> { inst.script(claude, "1.0; rm -rf /") }
    }

    @Test
    fun `new harnesses - runtime versions, policy and non-interactive`() {
        // DeepSeek Harness needs Node 24: added at 24, and a project pinned to Node 22 is refused
        val dsh = project().copy(stacks = emptyList(), harness = HarnessRef("deepseek-harness", "0.2.2"))
        assertTrue(gen.generate(dsh).files["agent/Dockerfile"]!!.contains("FROM node:24-bookworm-slim AS node"))
        assertFailsWith<Exception> { gen.generate(dsh.copy(stacks = listOf(StackSelection("node", "22")))) }
        assertFalse(registry.get("deepseek-harness").descriptor.interactive)

        // Qwen Code: system settings with the secret read denials, valid JSON
        val qwen = gen.generate(project().copy(harness = HarnessRef("qwen-code", "0.29.1"))).files
        val settings = qwen["conf/etc/qwen-code/settings.json"]!!
        kotlinx.serialization.json.Json.parseToJsonElement(settings)
        assertTrue(settings.contains("\"Read(**/.env)\""))
        assertEquals("qwen-code/0.29.1\n", qwen["conf/harness"])
        // the policy targets of every known harness are links in the shared image
        assertTrue(qwen["agent/Dockerfile"]!!.contains("'/etc/qwen-code/settings.json'"))

        // Crush's postinstall fetches its binary from GitHub: allowed for the installer only
        val crush = gen.generate(project().copy(harness = HarnessRef("crush", "0.104.0"))).files
        assertTrue("github.com" in crush["proxy/install-domains.txt"]!!.lines())
        assertFalse("github.com" in crush["proxy/allowed-domains.txt"]!!.lines())

        // agy: installed by script from Google's release manifest, checksum verified; the download host is install-only
        val inst = Installer(Compose("demo", ProjectStore(home).paths("demo")))
        val agy = inst.script(registry.get("agy").descriptor, "1.5.21")
        assertTrue(agy.contains("export PREFIX='/opt/harness/agy/1.5.21' VERSION='1.5.21'"))
        assertTrue(agy.contains("sha512sum -c -"))
        val agyFiles = gen.generate(project().copy(harness = HarnessRef("agy", "1.5.21"))).files
        assertTrue("storage.googleapis.com" in agyFiles["proxy/install-domains.txt"]!!.lines())
        assertFalse("storage.googleapis.com" in agyFiles["proxy/allowed-domains.txt"]!!.lines())
    }

    @Test
    fun `browser stack brings node, shm and no runtime domains`() {
        val p = project().copy(stacks = listOf(StackSelection("browser", "1.65.1")), harness = null)
        val out = gen.generate(p).files
        val df = out["agent/Dockerfile"]!!
        // node is added and installed before the browser that needs it
        assertTrue(df.contains("FROM node:22-bookworm-slim AS node"))
        assertTrue(df.indexOf("# --- Node.js") < df.indexOf("# --- Browser"))
        assertTrue(df.contains("npm install -g --no-fund --no-audit 'playwright@1.65.1'"))
        assertTrue(df.contains("playwright install --with-deps chromium"))
        val agent = yaml(out["compose.yaml"]!!).map("services").map("agent")
        assertEquals("1024m", agent.get<YamlScalar>("shm_size")!!.content)
        assertEquals("/usr/local/bin/chromium", agent.map("environment").get<YamlScalar>("PUPPETEER_EXECUTABLE_PATH")!!.content)
        // neither the browser nor the node it pulled in open domains to the agent
        assertFalse("registry.npmjs.org" in out["proxy/allowed-domains.txt"]!!.lines())
        // without the browser stack there is no shm_size
        assertTrue(yaml(gen.generate(project()).files["compose.yaml"]!!).map("services").map("agent").get<YamlNode>("shm_size") == null)
        assertTrue(out["conf/usr/local/lib/mia/verify-sandbox.sh"]!!.contains("Headless Chromium works"))
    }

    @Test
    fun `base image has python and the usual tools, the python stack adds uv`() {
        val bare = gen.generate(project().copy(stacks = emptyList(), harness = null)).files
        val df = bare["agent/Dockerfile"]!!
        for (pkg in listOf("python3", "python3-venv", "build-essential", "git", "ripgrep", "fd-find", "jq", "sqlite3")) {
            assertTrue(Regex("\\b${Regex.escape(pkg)}\\b").containsMatchIn(df), "missing $pkg")
        }
        assertTrue(df.contains("ln -sf /usr/bin/fdfind /usr/local/bin/fd"))
        assertFalse("pypi.org" in bare["proxy/allowed-domains.txt"]!!.lines(), "PyPI only with the python stack")

        val py = gen.generate(project().copy(stacks = listOf(StackSelection("python")), harness = null)).files
        assertTrue(py["agent/Dockerfile"]!!.contains("'uv==${mia.stack.PythonStack.UV_VERSION}'"))
        assertTrue("pypi.org" in py["proxy/allowed-domains.txt"]!!.lines())
        val c = yaml(py["compose.yaml"]!!)
        assertTrue("cache-uv:/home/mia/.cache/uv" in c.map("services").map("agent").get<YamlNode>("volumes")!!.strings())
        assertEquals("never", c.map("services").map("agent").map("environment").get<YamlScalar>("UV_PYTHON_DOWNLOADS")!!.content)
    }

    @Test
    fun `every LTS JDK is in the image and declared to Gradle and Maven`() {
        val out = gen.generate(project()).files
        val df = out["agent/Dockerfile"]!!
        for (v in listOf("17", "21", "25")) {
            assertTrue(df.contains("FROM eclipse-temurin:$v-jdk-noble AS jdk$v"))
            assertTrue(df.contains("COPY --from=jdk$v /opt/java/openjdk /usr/lib/jvm/temurin-$v"))
        }
        assertTrue(df.contains("ln -sfn /usr/lib/jvm/temurin-21 /opt/java/openjdk"))
        val gradle = out["conf/home/mia/.gradle/gradle.properties"]!!
        assertTrue(gradle.contains("org.gradle.java.installations.paths=/usr/lib/jvm/temurin-17,/usr/lib/jvm/temurin-21,/usr/lib/jvm/temurin-25"))
        assertTrue(gradle.contains("auto-download=false"))
        val toolchains = out["conf/home/mia/.m2/toolchains.xml"]!!
        assertTrue(toolchains.contains("<jdkHome>/usr/lib/jvm/temurin-17</jdkHome>"))
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(toolchains.byteInputStream()) // valid XML
        assertTrue(df.contains("ln -sfn '/etc/mia/conf/home/mia/.m2/toolchains.xml' '/home/mia/.m2/toolchains.xml'"))
        // JDKs Gradle provisions itself survive the container
        val mounts = yaml(out["compose.yaml"]!!).map("services").map("agent").get<YamlNode>("volumes")!!.strings()
        assertTrue("cache-gradlejdks:/home/mia/.gradle/jdks" in mounts)
        // Java 17 as the project default: same JDKs, another default
        val df17 = gen.generate(project().copy(stacks = listOf(StackSelection("java", "17")))).files["agent/Dockerfile"]!!
        assertTrue(df17.contains("ln -sfn /usr/lib/jvm/temurin-17 /opt/java/openjdk"))
        assertTrue(df17.contains("COPY --from=jdk21 /opt/java/openjdk /usr/lib/jvm/temurin-21"))
    }

    @Test
    fun `conversations live in the project's volume, the login in the shared state`() {
        val c = yaml(gen.generate(project()).files["compose.yaml"]!!)
        val mounts = c.map("services").map("agent").get<YamlNode>("volumes")!!.strings()
        assertTrue("hstate:/home/mia/.claude" in mounts)
        assertTrue("sessions:${Generator.SESSIONS_DIR}" in mounts)
        val vols = c.map("volumes")
        assertEquals("mia-hstate-claude-code", vols.map("hstate").get<YamlScalar>("name")!!.content)
        assertEquals("mia-demo-sessions", vols.map("sessions").get<YamlScalar>("name")!!.content)
        assertEquals("true", vols.map("sessions").get<YamlScalar>("external")!!.content)
        assertTrue("projects/" in registry.get("claude-code").descriptor.sessions)

        // a harness that keeps its conversations elsewhere (aider: in the working folder) gets no sessions volume
        val aider = yaml(gen.generate(project().copy(harness = HarnessRef("aider"))).files["compose.yaml"]!!)
        assertTrue(aider.map("services").map("agent").get<YamlNode>("volumes")!!.strings().none { it.startsWith("sessions:") })
        // shell only: neither state nor conversations
        val none = yaml(gen.generate(project().copy(harness = null)).files["compose.yaml"]!!)
        assertTrue(none.map("services").map("agent").get<YamlNode>("volumes")!!.strings().none { it.startsWith("sessions:") || it.startsWith("hstate:") })
    }

    @Test
    fun `sessions paths stay inside the harness state`() {
        val base = "name: x\ninstall: { method: npm, package: x }\nbin: [x]\nstateDir: /home/mia/.x\n"
        assertEquals(listOf("sessions/", "history.jsonl", "a/b/"), HarnessRegistry.parse(base + "sessions: [sessions/, history.jsonl, a/b/]\n", "test").sessions)
        for (bad in listOf("../x", "/abs", "a/../b", "./a", "a//b", "a b")) {
            assertFailsWith<Exception>(bad) { HarnessRegistry.parse(base + "sessions: [\"$bad\"]\n", "test") }
        }
        assertFailsWith<Exception> { HarnessRegistry.parse("name: x\ninstall: { method: npm, package: x }\nbin: [x]\nsessions: [s/]\n", "test") }
    }

    @Test
    fun `every built-in harness declares model families that the built-in list knows`() {
        val all = registry.all().associate { it.descriptor.name to it.descriptor }
        assertTrue(all.getValue("claude-code").ownCoAuthor)
        assertEquals(listOf("gpt"), all.getValue("codex").modelFamilies)
        val known = mia.harness.ModelCatalog.parse(mia.harness.ModelCatalog.builtIn())
        assertTrue(known.problems.isEmpty(), known.problems.toString())
        for (d in all.values) {
            assertTrue(d.modelFamilies.isNotEmpty(), d.name)
            for (f in d.modelFamilies) assertTrue(known.families[f]?.models?.isNotEmpty() == true, "${d.name}: $f")
        }
        val base = "name: x\ninstall: { method: npm, package: x }\nbin: [x]\n"
        assertFailsWith<Exception> { HarnessRegistry.parse(base + "modelFamilies: [\"Not A Name\"]\n", "test") }
    }

    @Test
    fun `binary descriptor without checksum is rejected`() {
        assertFailsWith<Exception> {
            HarnessRegistry.parse("name: x\ninstall: { method: binary, url: \"https://x.it/{version}\" }\nbin: [x]\n", "test")
        }
        val ok = HarnessRegistry.parse("name: x\ninstall: { method: binary, url: \"https://x.it/{version}\", sha256: { \"1.0\": abc } }\nbin: [x]\n", "test")
        assertEquals("x", ok.name)
    }

    @Test
    fun `domains`() {
        assertEquals(listOf(".anthropic.com", "x.it"), Domains.normalize(listOf("api.anthropic.com", ".anthropic.com", "anthropic.com", "x.it", "X.it")))
        assertTrue(Domains.valid(".example.com"))
        assertFalse(Domains.valid("http://x.it"))
        assertFalse(Domains.valid("x"))
        assertNotNull(Domains.risky("github.com"))
        assertNotNull(Domains.risky(".githubusercontent.com"))
    }
}

private typealias Compose = mia.docker.Compose
