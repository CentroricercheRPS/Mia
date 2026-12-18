package mia.packages

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import mia.Mia
import mia.core.MiaException
import mia.core.MiaHome
import mia.core.Os
import mia.core.Proc
import mia.core.ProcResult
import mia.gen.Generator
import mia.harness.HarnessRegistry
import mia.project.FolderBinding
import mia.project.GitHubPackages
import mia.project.GlobalConfig
import mia.project.HarnessRef
import mia.project.Mirror
import mia.project.Project
import mia.project.StackSelection
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackagesGatewayTest {
    private val tmp = Files.createTempDirectory("mia-packages").toFile()
    private val home = MiaHome(File(tmp, "home"))
    private val gen = Generator(HarnessRegistry(home), GlobalConfig())
    private val packages = GitHubPackages(repos = listOf("CentroricercheRPS/Billionaire"))

    private fun project(g: GitHubPackages = packages, mirror: Mirror = Mirror()) = Project(
        name = "demo",
        folders = listOf(FolderBinding("app", "/home/u/app", "/workspace/app")),
        stacks = listOf(StackSelection("java", "21")),
        harness = HarnessRef("codex", "1.0.0"),
        mirror = mirror,
        githubPackages = g,
    )

    private fun YamlMap.map(k: String) = get<YamlMap>(k)!!
    private fun YamlNode.strings(): List<String> = (this as YamlList).items.map { (it as YamlScalar).content }

    @AfterTest
    fun cleanUp() {
        Proc.interceptor = null
        tmp.deleteRecursively()
    }

    @Test
    fun `the token goes to the gateway alone, never to the agent`() {
        val files = gen.generate(project()).files
        val c = Yaml.default.parseToYamlNode(files["compose.yaml"]!!) as YamlMap
        val services = c.map("services")
        val agent = services.map("agent")
        val gw = services.map(PackagesGateway.HOST)
        assertNull(agent.get<YamlNode>("secrets"), "the agent has no secrets")
        assertTrue(PackagesGateway.HOST in agent.get<YamlNode>("depends_on")!!.strings())
        assertEquals(listOf(PackagesGateway.SECRET), gw.get<YamlNode>("secrets")!!.strings())
        assertEquals(listOf("sandbox", "egress"), gw.get<YamlNode>("networks")!!.strings())
        assertEquals(listOf("ALL"), gw.get<YamlNode>("cap_drop")!!.strings())
        assertEquals("true", gw.get<YamlScalar>("read_only")!!.content)
        assertNull(gw.get<YamlNode>("ports"))
        assertEquals("../run/github-packages", c.map("secrets").map(PackagesGateway.SECRET).get<YamlScalar>("file")!!.content)
        // the agent reaches the gateway directly, not through Squid
        assertTrue(files["compose.yaml"]!!.contains("NO_PROXY: \"localhost,127.0.0.1,packages\""))
        assertTrue(files.keys.none { it.startsWith("conf/") && files[it]!!.contains("Authorization") })
    }

    @Test
    fun `without repositories there is no gateway and the init script does nothing`() {
        val files = gen.generate(project(GitHubPackages())).files
        assertFalse(files.containsKey("packages/nginx.conf"))
        assertFalse(files["compose.yaml"]!!.contains("secrets:"))
        val init = files["conf${PackagesGateway.GRADLE_INIT}"]!!
        assertFalse(init.contains("miaRewrite"), init)
    }

    @Test
    fun `nginx allows only reads of the listed repositories`() {
        val conf = PackagesGateway.nginxConf(GitHubPackages(repos = listOf("CentroricercheRPS/Billionaire", "../etc", "acme/tools")))
        assertTrue(conf.contains("location /maven/CentroricercheRPS/Billionaire/ {"))
        assertTrue(conf.contains("proxy_pass https://maven.pkg.github.com/CentroricercheRPS/Billionaire/;"))
        assertTrue(conf.contains("location /maven/acme/tools/ {"))
        assertFalse(conf.contains("../etc"), "invalid entries are dropped")
        assertEquals(2, Regex("limit_except GET \\{ deny all; \\}").findAll(conf).count())
        assertTrue(conf.contains("location / { return 403; }"))
        assertTrue(conf.contains("proxy_ssl_verify on;"))
        assertFalse(conf.contains("\$http_authorization"), "the Authorization header is never logged")
        // redirects are followed without the token
        assertTrue(conf.contains("proxy_set_header Authorization \"\";"))
    }

    @Test
    fun `gradle and maven are routed to the gateway`() {
        val files = gen.generate(project(mirror = Mirror("https://nexus.example.internal/repository/public/"))).files
        val init = files["conf${PackagesGateway.GRADLE_INIT}"]!!
        assertTrue(init.contains("'centroricercherps/billionaire': 'CentroricercheRPS/Billionaire'"), init)
        assertTrue(init.contains("def miaGateway = '${PackagesGateway.BASE}'"))
        val settings = files["conf/home/mia/.m2/settings.xml"]!!
        assertTrue(settings.startsWith("<?xml"), "nothing may precede the XML declaration")
        assertTrue(settings.contains("<mirror><id>mia-github-github</id><mirrorOf>github</mirrorOf><url>${PackagesGateway.BASE}CentroricercheRPS/Billionaire/</url></mirror>"), settings)
        assertTrue(settings.contains("<mirrorOf>*,!github</mirrorOf>"), "the company mirror leaves GitHub Packages to the gateway")
        assertTrue(settings.contains("<nonProxyHosts>localhost|127.0.0.1|packages</nonProxyHosts>"))
        assertTrue(files["conf/home/mia/.gradle/gradle.properties"]!!.contains("nonProxyHosts=localhost|127.0.0.1|packages"))
    }

    @Test
    fun `project settings are validated`() {
        assertTrue(GitHubPackages.validRepo("CentroricercheRPS/Billionaire"))
        for (bad in listOf("owner", "owner/", "/repo", "a/b/c", "owner/..", "-x/y", "o w/r")) assertFalse(GitHubPackages.validRepo(bad), bad)
        val g = GitHubPackages(repos = listOf("a/b"), maven = mapOf("github" to "c/d", "bad id" to "a/b"))
        assertEquals(2, GitHubPackages.problems(g).size, GitHubPackages.problems(g).toString())
        assertEquals(mapOf("github" to "a/b"), GitHubPackages(repos = listOf("a/b")).mavenMirrors)
        assertEquals(emptyMap(), GitHubPackages(repos = listOf("a/b", "c/d")).mavenMirrors, "several repositories need explicit ids")
    }

    @Test
    fun `only the two named properties are read from gradle properties`() {
        val gradleHome = File(tmp, "gradle").apply { mkdirs() }
        File(gradleHome, "gradle.properties").writeText(
            "signing.password=very-secret\nother.token=ghp_notForTheGateway00000000000000000000\n" +
                "gh_user=octo-cat\ngh_token=ghp_abcdefghijklmnopqrstuvwxyz0123456789\n",
        )
        val creds = PackagesCredentials(env = mapOf("GRADLE_USER_HOME" to gradleHome.path), userHome = tmp.path)
        val (c, where) = creds.read(packages)
        assertEquals("octo-cat", c!!.user)
        assertTrue(where.endsWith("gradle.properties"))
        assertFalse(c.toString().contains("ghp_"), "the token never shows in messages")

        val file = File(tmp, "run/github-packages")
        creds.write(c, file)
        assertEquals("octo-cat\nghp_abcdefghijklmnopqrstuvwxyz0123456789\n", file.readText())
        assertFalse(file.readText().contains("very-secret") || file.readText().contains("notForTheGateway"))
        if (!Os.isWindows) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        creds.clear(file)
        assertTrue(file.exists() && file.readText().isEmpty(), "after the session the file stays, empty")

        // other names, the environment as fallback, and messages that never quote values
        val (none, why) = creds.read(packages.copy(userProperty = "gpr.user", tokenProperty = "gpr.key"))
        assertNull(none)
        assertTrue(why.contains("gpr.user") && !why.contains("ghp_"), why)
        val env = PackagesCredentials(env = mapOf("GITHUB_ACTOR" to "ci-bot", "GITHUB_TOKEN" to "ghs_abcdefghijklmnopqrstuvwxyz012345"), userHome = tmp.path)
        assertEquals("ci-bot", env.read(packages).first!!.user)
        val bad = PackagesCredentials(env = mapOf("GITHUB_ACTOR" to "ci-bot", "GITHUB_TOKEN" to "not a token\""), userHome = tmp.path)
        assertNull(bad.read(packages).first)
    }

    @Test
    fun `a session does not start without the credentials`() {
        Proc.interceptor = { cmd -> if (cmd.first().contains("docker")) ProcResult(1, "", "no docker in the test") else null }
        val mia = Mia(home, PackagesCredentials(env = emptyMap(), userHome = tmp.path))
        val p = project()
        mia.store.save(p)
        val e = assertFailsWith<MiaException> { mia.up(p) {} }
        assertTrue(e.message!!.contains("gh_user") && e.message!!.contains("gradle.properties"), e.message)
        assertTrue(mia.paths(p).githubPackagesSecret.exists(), "compose always finds the secret file (empty here)")
        assertEquals("", mia.paths(p).githubPackagesSecret.readText())
    }
}
