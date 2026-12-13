import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApkSigningConfig
import com.android.build.api.variant.AndroidComponentsExtension
import com.android.build.api.variant.ScopedArtifacts
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import org.w3c.dom.Element
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.Properties
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    base
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
}

// Settings come from any Gradle property source, as the SDK's own template reads them, else the gitignored
// local.properties. TPP's build host writes its own into gradle.properties; the commit hook keeps them out of the
// committed one (gradle-properties-build-host). Read once here; the modules take extra["prop"], and
// extra["localProperties"] for what only local.properties says (the root project is configured before them).
val localProperties =
    Properties().apply {
        rootDir
            .resolve("local.properties")
            .takeIf { it.isFile }
            ?.reader()
            ?.use(::load)
    }
val prop: (String) -> String? = { key -> findProperty(key)?.toString() ?: localProperties.getProperty(key) }

// Which build-host settings gradle.properties carries, by name only: their values may hold the TAK credential.
allprojects
    .map { it.projectDir.resolve("gradle.properties") }
    .filter { it.isFile }
    .flatMap { file ->
        Properties()
            .apply { file.reader().use(::load) }
            .stringPropertyNames()
            .filter { it.startsWith("takrepo.") || it.startsWith("sdk.path") || it == "takdev.plugin" || "org.gradle.project." in it }
    }.takeIf { it.isNotEmpty() }
    ?.let { logger.lifecycle("gradle.properties sets ${it.sorted().joinToString()}") }
extra["prop"] = prop
extra["localProperties"] = localProperties

// The SDK development key from the four takDebugKey settings, for :app's debug APK and :audio's instrumented test
// APK (extra["takDebugKey"]). It changes [config] only when all four exist, so a missing one never nulls AGP's
// debug config, and says whether it did.
val takDebugKey: (ApkSigningConfig) -> Boolean = { config ->
    val (keyFile, storePass, alias, keyPass) =
        listOf("takDebugKeyFile", "takDebugKeyFilePassword", "takDebugKeyAlias", "takDebugKeyPassword").map(prop)
    if (keyFile != null && storePass != null && alias != null && keyPass != null) {
        config.storeFile = rootProject.file(keyFile) // absolute stays absolute; relative means the repo root
        config.storePassword = storePass
        config.keyAlias = alias
        config.keyPassword = keyPass
        true
    } else {
        false
    }
}
extra["takDebugKey"] = takDebugKey

// The SHA-256 digest of that key's certificate (apksigner verify --print-certs on a debug APK): public, so a debug
// build's one pin on either side of the binder, :app's for the service and :audio's for ATAK (extra["sdkKeySha256"]).
extra["sdkKeySha256"] = "ccb0994def1e512877a02bf84ef1099ebae3d156dd78e638b77f5c31c9ac7234" // pragma: allowlist secret

/**
 * Fails unless the merged [manifest] exports exactly [exported] (extra["surfaceExported"] of its module), requests
 * exactly [permissions] (extra["surfacePermissions"]), declares exactly the foreground-service types
 * [serviceTypes] (extra["surfaceServiceTypes"]) and runs each component in its process from [processes]
 * (extra["surfaceProcesses"]), or in the default process when it has no entry. Anything but an absent attribute or
 * a literal false counts as exported, so a resource reference cannot hide one.
 */
fun checkManifestSurface(
    manifest: File,
    exported: Set<String>,
    permissions: Set<String>,
    serviceTypes: Set<String>,
    processes: Map<String, String>,
) {
    val ns = "http://schemas.android.com/apk/res/android"
    val doc =
        DocumentBuilderFactory
            .newInstance()
            .apply {
                isNamespaceAware = true
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder()
            .parse(manifest)

    fun elements(vararg tags: String) =
        tags.flatMap { tag ->
            doc.getElementsByTagName(tag).let { l ->
                List(l.length) {
                    l.item(it) as Element
                }
            }
        }
    val exportedFound =
        elements("activity", "activity-alias", "service", "receiver", "provider")
            .filter { it.getAttributeNS(ns, "exported") !in setOf("", "false") }
            .map { it.getAttributeNS(ns, "name") }
            .toSet()
    val permissionsFound = elements("uses-permission", "uses-permission-sdk-23").map { it.getAttributeNS(ns, "name") }.toSet()
    val serviceTypesFound =
        elements("service")
            .map { it.getAttributeNS(ns, "foregroundServiceType") }
            .filter { it.isNotEmpty() }
            .flatMap { it.split('|') }
            .toSet()
    val processesFound =
        elements("activity", "activity-alias", "service", "receiver", "provider")
            .filter { it.getAttributeNS(ns, "process").isNotEmpty() }
            .associate { it.getAttributeNS(ns, "name") to it.getAttributeNS(ns, "process") }
    check(exportedFound == exported) { "Exported components: $exportedFound" }
    check(permissionsFound == permissions) { "Requested permissions: $permissionsFound" }
    check(serviceTypesFound == serviceTypes) { "Foreground-service types: $serviceTypesFound" }
    check(processesFound == processes) { "Component processes: $processesFound" }
}

// Plugin code runs on ATAK's kotlin-stdlib: compile every module for exactly that level.
val atakKotlin =
    KotlinVersion.fromVersion(
        libs.versions.kotlinStdlib
            .get()
            .substringBeforeLast('.'),
    )

// ATAK ships these groups at runtime and its copies win: the SDK's docs/dependencies.txt
// (civReleaseRuntimeClasspath, test libraries left out), plus libraries vendored into main.jar.
// Declare them compileOnly.
val atakShips =
    Regex(
        listOf(
            """androidx(\..+)?""",
            """org\.jetbrains(\.kotlinx?)?""",
            """com\.squareup\.(okhttp3|okio)""",
            """com\.google\.(guava|errorprone|code\.findbugs)""",
            """gov\.tak(\..+)?""",
            """io\.github\.missioncommand""",
            """org\.greenrobot|com\.caverock|com\.github\.mik3y|org\.gavaghan|javax\.inject|org\.jspecify""",
            """org\.simpleframework|org\.apache\.sanselan|commons-lang|com\.ekito(\..+)?|ch\.acra|org\.achartengine|org\.gdal""",
            """com\.google\.zxing|me\.dm7\.barcodescanner|com\.github\.kenglxn\.QRGen""",
        ).joinToString("|"),
    )

// The one exception: :audio runs in the plugin APK's own process, which has no ATAK copies, and bundles exactly
// ATAK's stdlib (plan N13) plus the dependencies its own POM declares. :app ships :audio in the APK, so the stdlib
// reaches its runtime classpaths through the dependency on :audio, which excludes the annotations (no runtime
// use). :app's own code still compiles against the stdlib compileOnly, and the release keep rules leave kotlin.*
// where ATAK's copy wins. :core never passes.
val kotlinStdlib = "org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlinStdlib.get()}"
val bundledStdlib =
    mapOf(
        ":audio" to setOf(kotlinStdlib, "org.jetbrains:annotations:13.0"),
        ":app" to setOf(kotlinStdlib),
    )

subprojects {
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
            apiVersion = atakKotlin // no API newer than ATAK's runtime
            languageVersion = atakKotlin
            allWarningsAsErrors = true
            // ATAK's release mapping breaks invokedynamic lambdas. String templates compile to StringBuilder,
            // not invokedynamic, so the bytecode has no invokedynamic at all.
            freeCompilerArgs.addAll("-Xlambdas=class", "-Xsam-conversions=class", "-Xstring-concat=inline")
        }
    }
    val bundled = bundledStdlib[project.path].orEmpty()
    val runtimeClasspaths =
        configurations.matching {
            it.name.endsWith("RuntimeClasspath", ignoreCase = true) && !it.name.contains("test", ignoreCase = true)
        }
    runtimeClasspaths.configureEach {
        resolutionStrategy.eachDependency {
            val coordinates = "${requested.group}:${requested.name}:${requested.version}"
            check(!atakShips.matches(requested.group) || coordinates in bundled) {
                "ATAK ships $coordinates; declare it compileOnly"
            }
        }
    }
    // No task of :core resolves its own runtime classpath, and :app's exception now lets the stdlib through, so
    // check resolves every guarded classpath itself: the guard sees each module's own dependencies.
    val checkAtakShips =
        tasks.register("checkAtakShips") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            description = "Resolves every runtime classpath through the ATAK-ships guard."
            doLast {
                runtimeClasspaths.forEach { classpath ->
                    classpath.incoming.resolutionResult.allDependencies
                        .filterIsInstance<UnresolvedDependencyResult>()
                        .firstOrNull()
                        ?.let { throw GradleException("${classpath.name}: ${it.failure.message}", it.failure) }
                }
            }
        }
    plugins.withType<LifecycleBasePlugin> { tasks.named("check") { dependsOn(checkAtakShips) } }

    // Each APK module's whole surface (plan §4.5), one check for all, against the module's own expected sets. A
    // module that sets none fails to configure.
    listOf("com.android.application", "com.android.library").forEach { id ->
        plugins.withId(id) {
            extensions.getByType(AndroidComponentsExtension::class.java).onVariants { variant ->
                @Suppress("UNCHECKED_CAST")
                val expected = listOf("surfaceExported", "surfacePermissions", "surfaceServiceTypes").map { extra[it] as Set<String> }

                @Suppress("UNCHECKED_CAST")
                val processes = extra["surfaceProcesses"] as Map<String, String>
                val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
                val checkSurface =
                    tasks.register("check${variant.name.replaceFirstChar { it.uppercase() }}ManifestSurface") {
                        group = LifecycleBasePlugin.VERIFICATION_GROUP
                        description = "Checks the merged manifest's exported components, permissions, service types and processes."
                        inputs.file(manifest)
                        doLast { checkManifestSurface(manifest.get().asFile, expected[0], expected[1], expected[2], processes) }
                    }
                tasks.named("check") { dependsOn(checkSurface) }
            }
        }
    }
}

// One class file's constant pool, read with DataInputStream.
class ConstantPool(
    input: InputStream,
) {
    private val tags: IntArray
    private val first: IntArray
    private val second: IntArray
    private val utf8: Array<String?>
    val thisClass: String
    val supertypes: List<String> // the superclass, then the interfaces

    init {
        val data = DataInputStream(input.buffered())
        check(data.readInt() == 0xCAFEBABE.toInt()) { "not a class file" }
        data.skipBytes(4) // minor and major version
        val count = data.readUnsignedShort()
        tags = IntArray(count)
        first = IntArray(count)
        second = IntArray(count)
        utf8 = arrayOfNulls(count)
        var i = 1
        while (i < count) {
            val tag = data.readUnsignedByte()
            tags[i] = tag
            when (tag) {
                1 -> {
                    utf8[i] = data.readUTF() // the class file's modified UTF-8, as DataInput defines it
                }

                3, 4 -> {
                    data.readInt()
                }

                5, 6 -> {
                    data.readLong()
                    i++ // a long or double takes two entries
                }

                7, 8, 16, 19, 20 -> {
                    first[i] = data.readUnsignedShort()
                }

                9, 10, 11, 12, 17, 18 -> {
                    first[i] = data.readUnsignedShort()
                    second[i] = data.readUnsignedShort()
                }

                15 -> {
                    data.skipBytes(3)
                }

                else -> {
                    error("unknown constant tag $tag") // never skipped: its length is unknown
                }
            }
            i++
        }
        data.skipBytes(2) // access flags
        thisClass = className(data.readUnsignedShort())
        val superClass = data.readUnsignedShort() // 0 only for java/lang/Object and module-info
        val interfaces = List(data.readUnsignedShort()) { className(data.readUnsignedShort()) }
        supertypes = listOfNotNull(superClass.takeIf { it != 0 }?.let(::className)) + interfaces
    }

    val indices get() = 1 until tags.size

    fun tag(index: Int) = tags[index]

    private fun text(index: Int) = checkNotNull(utf8[index]) { "constant $index is not text" }

    // A class constant's name, array forms included: [Ljava/lang/reflect/Method;
    fun className(index: Int) = text(first[index])

    // A field or method reference (tags 9, 10, 11): its owner's name and its own name.
    fun member(index: Int) = className(first[index]) to text(first[second[index]])

    // A name-and-type constant's descriptor (tag 12).
    fun descriptor(index: Int) = text(second[index])

    // What this class references outside `own`: each class (arrays unwrapped) as owner, and each field and method
    // as owner.name, without descriptors.
    fun surface(own: (String) -> Boolean): Set<String> =
        indices.mapNotNullTo(sortedSetOf()) { n ->
            when (tags[n]) {
                7 -> className(n).trimStart('[').removeSurrounding("L", ";").takeIf { it.length > 1 && !own(it) }
                9, 10, 11 -> member(n).takeUnless { own(it.first) }?.let { "${it.first}.${it.second}" }
                else -> null
            }
        }
}

// Each class's supertypes, for the rules that match through them: from the scanned classes, then the compile
// classpath, then the JDK that runs the build (the SDK-free :core has no android.jar). A class found nowhere has none.
class Hierarchy(
    scanned: List<ConstantPool>,
    classpath: Iterable<File>,
) : AutoCloseable {
    private val direct = scanned.associateTo(HashMap()) { it.thisClass to it.supertypes }
    private val zips = classpath.filter { it.isFile }.map(::ZipFile)
    private val dirs = classpath.filter { it.isDirectory }
    private val jdk = Files.list(FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules")).use { it.toList() }
    private val lineages = HashMap<String, Set<String>>()

    private fun supertypes(name: String): List<String> =
        direct.getOrPut(name) {
            val file = "$name.class"
            val input =
                zips.firstNotNullOfOrNull { zip -> zip.getEntry(file)?.let(zip::getInputStream) }
                    ?: dirs.map { File(it, file) }.firstOrNull { it.isFile }?.inputStream()
                    ?: jdk.map { it.resolve(file) }.firstOrNull(Files::isRegularFile)?.let(Files::newInputStream)
            input?.use { ConstantPool(it).supertypes }.orEmpty()
        }

    // The class itself, then every supertype.
    fun lineage(name: String): Set<String> =
        lineages.getOrPut(name) {
            val seen = linkedSetOf(name)
            val queue = ArrayDeque(seen)
            while (queue.isNotEmpty()) supertypes(queue.removeFirst()).filter(seen::add).forEach(queue::addLast)
            seen
        }

    override fun close() = zips.forEach(ZipFile::close)
}

// The rules of gradle/class-scan-rules.txt, applied to one class file's constant pool. The file fails closed: a blank
// file, an empty section, a lost rule kind or a lost pinned rule stops the build.
class ClassScanRules(
    lines: List<String>,
) {
    private val packages = mutableListOf<String>()
    private val classes = mutableSetOf<String>()
    private val methods = mutableSetOf<Pair<String, String>>()
    private val packageMethods = mutableListOf<Pair<String, String>>()
    private val fields = mutableSetOf<Pair<String, String>>()
    private val descriptorType = Regex("L([^;]+);")
    private val internalName = Regex("[\\w/\$]*") // java/lang/String; a tab or a dot fails to parse

    // The rules no edit of the file may drop, and no exception may lift.
    val pinned =
        listOf(
            "package java/lang/reflect/",
            "package dalvik/system/",
            "class java/lang/ClassLoader",
            "method com/atakmap/comms/http/TakHttpClient2 get",
            "method com/atakmap/comms/http/TakHttpClient2 getGZip",
            "method com/atakmap/comms/http/TakHttpClient2 head",
        )

    // Every rule as written, words single-spaced: what an exception names.
    val all: Set<String>

    // -Xlambdas=class, -Xsam-conversions=class and -Xstring-concat=inline leave Kotlin no reason for these. Always on.
    private val handleConstants =
        mapOf(15 to "method handle constant", 16 to "method type constant", 17 to "dynamic constant", 18 to "invokedynamic")

    init {
        val sections = mutableListOf<Pair<String, MutableList<String>>>()
        lines.forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("## ")) {
                sections += line to mutableListOf()
                return@forEach
            }
            val rule = line.substringBefore('#').trim().takeIf { it.isNotEmpty() } ?: return@forEach
            val words = rule.split(' ').filter(String::isNotEmpty)
            val section = sections.lastOrNull() ?: error("class-scan-rules.txt: '$rule' is outside a ## section")
            section.second += words.joinToString(" ")
            when {
                !words.all(internalName::matches) -> error("class-scan-rules.txt: cannot read '$rule'")
                words.size == 2 && words[0] == "package" && words[1].endsWith("/") -> packages += words[1]
                words.size == 2 && words[0] == "class" -> classes += words[1]
                words.size == 3 && words[0] == "method" && words[1].endsWith("/") -> packageMethods += words[1] to words[2]
                words.size == 3 && words[0] == "method" -> methods += words[1] to words[2]
                words.size == 3 && words[0] == "field" -> fields += words[1] to words[2]
                else -> error("class-scan-rules.txt: cannot read '$rule'")
            }
        }
        check(sections.isNotEmpty()) { "class-scan-rules.txt has no rules" }
        sections.filter { it.second.isEmpty() }.forEach { error("class-scan-rules.txt: section '${it.first}' has no rules") }
        check(listOf(packages, classes, methods, packageMethods, fields).none { it.isEmpty() }) { "class-scan-rules.txt lost a rule kind" }
        all = sections.flatMap { it.second }.toSet()
        pinned.filter { it !in all }.forEach { error("class-scan-rules.txt lost the pinned rule '$it'") }
    }

    // A class rule also matches every subtype. A package rule matches by name only: java/lang/Class implements
    // java/lang/reflect/Type. Each hit comes with the rule that made it.
    private fun forbidden(
        name: String,
        lineage: (String) -> Set<String>,
    ): Pair<String, String>? =
        packages.firstOrNull { name.startsWith(it) }?.let { name to "package $it" }
            ?: lineage(name).firstOrNull { it in classes }?.let { (if (it == name) name else "$name (a $it)") to "class $it" }

    private fun callRule(member: Pair<String, String>): String? =
        if (member in methods) {
            "method ${member.first} ${member.second}"
        } else {
            packageMethods
                .firstOrNull { (owner, name) -> member.first.startsWith(owner) && member.second == name }
                ?.let { "method ${it.first} ${it.second}" }
        }

    /** Every forbidden reference in [pool], with the rule it breaks; null for the constants no rule names. */
    fun hits(
        pool: ConstantPool,
        lineage: (String) -> Set<String>,
    ): Map<String, String?> {
        val hits = sortedMapOf<String, String?>()
        for (n in pool.indices) {
            when (pool.tag(n)) {
                // Any class used, array forms included.
                7 -> {
                    pool
                        .className(n)
                        .trimStart('[')
                        .removeSurrounding("L", ";")
                        .let { forbidden(it, lineage) }
                        ?.let { hits += it }
                }

                // The JVM resolves a member through its owner's supertypes: Sub.setDefault reaches Authenticator's.
                9, 10, 11 -> {
                    val (owner, name) = pool.member(n)
                    val rule: (String) -> String? =
                        if (pool.tag(n) == 9) { o -> "field $o $name".takeIf { (o to name) in fields } } else { o -> callRule(o to name) }
                    lineage(owner).firstNotNullOfOrNull { o -> rule(o)?.let { o to it } }?.let { (o, r) ->
                        hits[if (o == owner) "$owner.$name" else "$owner.$name (in $o)"] = r
                    }
                }

                // The type of every field or method used, even when no class constant names it.
                12 -> {
                    descriptorType.findAll(pool.descriptor(n)).mapNotNull { forbidden(it.groupValues[1], lineage) }.forEach { hits += it }
                }

                15, 16, 17, 18 -> {
                    hits[handleConstants.getValue(pool.tag(n))] = null
                }
            }
        }
        return hits
    }
}

// A plugin's reviewed exceptions to the deny rules, gradle/class-scan-exceptions-<module>.txt: each lets one class, by
// its exact name, reach what one rule denies, nothing else. Nested classes and lambdas are other classes. The file
// fails closed: an exception outside a "## " section (which says why, and where it was reviewed), for a rule the
// deny file does not have, for a pinned rule, or that no scanned class uses, stops the build. invokedynamic and the
// other handle constants have no rule, so nothing lifts them.
class ClassScanExceptions(
    lines: List<String>,
    rules: ClassScanRules,
) {
    private val allowed = mutableSetOf<Pair<String, String>>()
    private val used = mutableSetOf<Pair<String, String>>()
    private val className = Regex("[\\w\$]+(/[\\w\$]+){1,}") // a/b/C: at least one package

    init {
        var section = false
        lines.forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("## ")) {
                section = true
                return@forEach
            }
            val entry = line.substringBefore('#').trim().takeIf { it.isNotEmpty() } ?: return@forEach
            val words = entry.split(' ').filter(String::isNotEmpty)
            check(section) { "class-scan exceptions: '$entry' is outside a ## section that says why" }
            check(words.size >= 4 && words[0] == "allow" && className.matches(words[1])) { "class-scan exceptions: cannot read '$entry'" }
            val rule = words.drop(2).joinToString(" ")
            check(rule in rules.all) { "class-scan exceptions: '$rule' is not a rule in class-scan-rules.txt" }
            check(rule !in rules.pinned) { "class-scan exceptions: the pinned rule '$rule' cannot be lifted" }
            check(allowed.add(words[1] to rule)) { "class-scan exceptions: '$entry' is listed twice" }
        }
    }

    /** The classes some exception names. */
    val classes: Set<String> get() = allowed.mapTo(sortedSetOf()) { it.first }

    /** Whether [cls] may break [rule]; a use is remembered, so an exception nothing uses can be refused. */
    fun allows(
        cls: String,
        rule: String?,
    ): Boolean = rule != null && (cls to rule).let { it in allowed && used.add(it).let { true } }

    fun unused(): List<String> = (allowed - used).map { "allow ${it.first} ${it.second}" }
}

// The deny scan (AGENTS.md): plugin code may not reach the entry points the rules enumerate.
abstract class ScanClasses : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val rules: RegularFileProperty

    @get:Classpath
    abstract val jars: ListProperty<RegularFile>

    @get:Classpath
    abstract val dirs: ListProperty<Directory>

    // Read only for supertypes, never scanned.
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    // Supertypes also resolve from the JDK that runs the build (jrt:/): a JDK change reruns the scan.
    @get:Input
    val javaVersion: String = System.getProperty("java.version")

    @get:Input
    val javaVendor: String = System.getProperty("java.vendor")

    @get:OutputFile
    abstract val report: RegularFileProperty

    // The plugin's namespace: its generated R classes stay out of the surface.
    @get:Input
    @get:Optional
    abstract val namespace: Property<String>

    @get:OutputFile
    abstract val surface: RegularFileProperty

    // scanProbes: every class must be refused, so a scanner or rule that lets one through fails the build. A probe an
    // exception names must pass instead, which checks the exceptions too.
    @get:Input
    abstract val refuseAll: Property<Boolean>

    // The module's reviewed exceptions (ClassScanExceptions); none when the file does not exist.
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val exceptions: ConfigurableFileCollection

    @TaskAction
    fun scan() {
        val out = report.get().asFile
        out.delete() // a failed run never leaves the last run's clean report behind
        val file = rules.get().asFile
        if (!file.isFile) throw GradleException("$file is missing")
        val rules = ClassScanRules(file.readLines())
        val exemptions =
            ClassScanExceptions(
                exceptions.files
                    .filter { it.isFile }
                    .also { check(it.size <= 1) { "more than one class-scan exceptions file: $it" } }
                    .flatMap { it.readLines() },
                rules,
            )
        val read = mutableListOf<Pair<String, Result<ConstantPool>>>()

        fun record(
            label: String,
            open: () -> InputStream,
        ) {
            read += label to runCatching { open().use(::ConstantPool) }
        }

        // AGP dexes every file whose name ends in .class, in any case: match the same way.
        fun isClass(name: String) = name.endsWith(".class", ignoreCase = true)
        dirs.get().map { it.asFile }.filter { it.isDirectory }.forEach { root ->
            root.walk().filter { it.isFile && isClass(it.name) }.forEach { f ->
                record(f.relativeTo(root).invariantSeparatorsPath) { f.inputStream() }
            }
        }
        jars.get().map { it.asFile }.forEach { jar ->
            ZipFile(jar).use { zip ->
                zip.entries().asSequence().filter { !it.isDirectory && isClass(it.name) }.forEach { entry ->
                    record("${jar.name}!${entry.name}") { zip.getInputStream(entry) }
                }
            }
        }
        // Every class is read before any is judged: the rules match through the scanned classes' supertypes too.
        val pools = read.mapNotNull { it.second.getOrNull() }
        val exempted = mutableMapOf<String, Set<String>>()
        val results =
            Hierarchy(pools, classpath.files)
                .use { hierarchy ->
                    read.map { (label, pool) ->
                        label to
                            try {
                                val cls = pool.getOrThrow().thisClass
                                val (waived, left) =
                                    rules.hits(pool.getOrThrow(), hierarchy::lineage).entries.partition { exemptions.allows(cls, it.value) }
                                if (waived.isNotEmpty()) exempted[label] = waived.mapTo(sortedSetOf()) { "${it.key} by '${it.value}'" }
                                left.mapTo(sortedSetOf()) { it.key }
                            } catch (e: Exception) {
                                // A probe the scan cannot judge is a scanner fault, not a refusal.
                                if (refuseAll.get()) throw GradleException("Cannot scan probe $label", e)
                                setOf("unreadable ($e)") // a class the scan cannot read is refused
                            }
                    }
                }.sortedBy { it.first }
        val failed = results.filter { it.second.isNotEmpty() }
        out.writeText(
            results.joinToString("") { (label, hits) ->
                val note = exempted[label]?.let { " (exempted: ${it.joinToString()})" }.orEmpty()
                "$label: ${hits.joinToString().ifEmpty { "ok" }}$note\n"
            } +
                "${results.size} classes, ${failed.size} with forbidden references, ${exempted.size} with exceptions\n",
        )
        val own = pools.map { it.thisClass }.toSet()
        val generated = namespace.orNull?.let { Regex(Regex.escape(it.replace('.', '/')) + "/R(\\$.*)?") }
        surface.get().asFile.writeText(
            pools
                .flatMapTo(sortedSetOf()) { pool -> pool.surface { it in own || generated?.matches(it) == true } }
                .joinToString("") { "$it\n" },
        )
        if (results.isEmpty()) throw GradleException("No classes to scan: the scan's inputs are wired wrong")
        exemptions.unused().takeIf { it.isNotEmpty() }?.let {
            throw GradleException("Exceptions no scanned class uses; remove them:\n" + it.joinToString("\n") { e -> "  $e" })
        }
        if (refuseAll.get()) {
            val mustPass = exemptions.classes.map { "$it.class" }.toSet()
            val wrong =
                results.filter { (label, hits) ->
                    val named = mustPass.any { label == it || label.endsWith("!$it") }
                    if (named) hits.isNotEmpty() else hits.isEmpty()
                }
            if (wrong.isEmpty()) return
            throw GradleException(
                "The scan judged these probes wrongly (gradle/class-scan-rules.txt and the probes' exceptions):\n" +
                    wrong.joinToString("\n") { "  ${it.first}: ${it.second.joinToString().ifEmpty { "passed" }}" },
            )
        }
        if (failed.isNotEmpty()) {
            throw GradleException(
                "Forbidden references (gradle/class-scan-rules.txt):\n" +
                    failed.joinToString("\n") { (label, hits) -> "  $label: ${hits.joinToString()}" },
            )
        }
    }
}

// J1's reviewed guard (AGENTS.md): the external surface a scan computed must match gradle/class-surface-<module>.txt
// exactly. It never writes the file: writeClassSurface does, and review reads the diff.
abstract class CheckClassSurface : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val surface: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val lock: RegularFileProperty

    @TaskAction
    fun compare() {
        val computed = surface.get().asFile.readText()
        val locked = lock.get().asFile.readText()
        if (computed == locked) return
        val now = computed.lines().filter(String::isNotEmpty).toSet()
        val then = locked.lines().filter(String::isNotEmpty).toSet()
        val diff = (now - then).map { "+$it" } + (then - now).map { "-$it" }
        throw GradleException(
            "${lock.get().asFile.name} does not match the compiled classes. Run ./gradlew writeClassSurface and " +
                "review the diff:\n" +
                diff.ifEmpty { listOf("(the same lines: sorted, unique, one per line)") }.joinToString("\n") { "  $it" },
        )
    }
}

abstract class WriteClassSurface : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val surface: RegularFileProperty

    @get:Internal
    abstract val lock: RegularFileProperty

    @TaskAction
    fun write() = lock.get().asFile.writeText(surface.get().asFile.readText())
}

// Each module scans the classes it compiles, and nothing else: :core its jar, resources included, as :app receives it
// (the SDK-free job runs that), :audio and :app every variant's own classes. :core and :app run in ATAK's process;
// :audio runs in the APK's own process but ships in the same APK, and its ipc classes run in ATAK's too. Test classes
// are never scanned, nor the libraries the APK bundles, which are owner-approved and locked in app/gradle.lockfile:
// protobuf-javalite (B5), which reads its messages through reflection, and :audio's kotlin-stdlib (N13). The surface
// lock covers :core, :audio's release and :app's civRelease. All of it hangs off check.
subprojects {
    val lock = rootProject.layout.projectDirectory.file("gradle/class-surface-${project.name}.txt")
    tasks.withType<ScanClasses>().configureEach {
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        description = "Scans the module's own classes for forbidden references."
        rules = rootProject.layout.projectDirectory.file("gradle/class-scan-rules.txt")
        report = project.layout.buildDirectory.file("reports/class-scan/$name.txt")
        surface = project.layout.buildDirectory.file("reports/class-surface/$name.txt")
        refuseAll.convention(false)
        exceptions.from(rootProject.layout.projectDirectory.file("gradle/class-scan-exceptions-${project.name}.txt"))
    }
    tasks.withType<CheckClassSurface>().configureEach {
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        description = "Checks the external classes and members the module's classes use against ${lock.asFile.name}."
        this.lock = lock
    }
    tasks.withType<WriteClassSurface>().configureEach {
        description = "Rewrites ${lock.asFile.name} from the compiled classes, for review."
        this.lock = lock
    }
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        val scan =
            tasks.register<ScanClasses>("scanClasses") {
                jars.add(tasks.named<Jar>("jar").flatMap { it.archiveFile })
                classpath.from(configurations.named("compileClasspath"))
            }
        val checkSurface = tasks.register<CheckClassSurface>("checkClassSurface") { surface = scan.flatMap { it.surface } }
        tasks.register<WriteClassSurface>("writeClassSurface") { surface = scan.flatMap { it.surface } }
        tasks.named("check") { dependsOn(scan, checkSurface) }
        // The scanner itself: the same scan over :core's probe classes must refuse every one of them.
        extensions.getByType<SourceSetContainer>().matching { it.name == "probe" }.configureEach {
            val probes =
                tasks.register<ScanClasses>("scanProbes") {
                    description = "Checks that the scan refuses every probe class."
                    dirs.add(tasks.named<KotlinJvmCompile>(getCompileTaskName("kotlin")).flatMap { it.destinationDirectory })
                    classpath.from(configurations.named(compileClasspathConfigurationName))
                    refuseAll = true
                    exceptions.setFrom(project.file("src/probe/class-scan-exceptions.txt"))
                }
            tasks.named("check") { dependsOn(probes) }
        }
    }
    listOf("com.android.application", "com.android.library").forEach { id ->
        pluginManager.withPlugin(id) {
            val all =
                tasks.register("scanClasses") {
                    group = LifecycleBasePlugin.VERIFICATION_GROUP
                    description = "Scans every variant's own classes for forbidden references."
                }
            val checkSurface = tasks.register<CheckClassSurface>("checkClassSurface")
            val writeSurface = tasks.register<WriteClassSurface>("writeClassSurface")
            tasks.named("check") { dependsOn(all, checkSurface) }
            // The variant that ships: TPP builds civRelease, and :audio's release goes into it.
            val shipped = if (id == "com.android.application") "civRelease" else "release"
            val components = extensions.getByType(AndroidComponentsExtension::class.java)
            components.onVariants { variant ->
                val scan =
                    tasks.register<ScanClasses>("scan${variant.name.replaceFirstChar { it.uppercase() }}Classes") {
                        namespace = variant.namespace
                        classpath.from(variant.compileClasspath, components.sdkComponents.bootClasspath)
                    }
                // The module's own classes: :core is scanned on its own, and bundled libraries are not scanned.
                variant.artifacts
                    .forScope(ScopedArtifacts.Scope.PROJECT)
                    .use(scan)
                    .toGet(ScopedArtifact.CLASSES, ScanClasses::jars, ScanClasses::dirs)
                all.configure { dependsOn(scan) }
                // Without it, the surface tasks have no input and fail.
                if (variant.name == shipped) {
                    checkSurface.configure { surface = scan.flatMap { it.surface } }
                    writeSurface.configure { surface = scan.flatMap { it.surface } }
                }
            }
        }
    }
}

// gradle/atak-lines.txt is the one list of the ATAK lines the plugin ships (MAINTAINING.md, ATAK lines). The records each line
// needs elsewhere follow it: its trust lines for TPP's devkit build, and its main.jar's sweep into the deny rules. A
// line added without them, or retired with them left behind, fails here, without the SDK.
val checkAtakLines by tasks.registering {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks that each ATAK line in gradle/atak-lines.txt, and only those, has its trust lines and sweep record."
    val table = layout.projectDirectory.file("gradle/atak-lines.txt").asFile
    val metadata = layout.projectDirectory.file("gradle/verification-metadata.xml").asFile
    val rules = layout.projectDirectory.file("gradle/class-scan-rules.txt").asFile
    val properties = layout.projectDirectory.file("gradle.properties").asFile
    listOf(table, metadata, rules, properties).forEach { inputs.file(it) }
    doLast {
        val problems = mutableListOf<String>()
        val hex = Regex("[0-9a-f]{64}")
        val rows =
            table
                .readLines()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .map { row -> row.split(' ', '\t').filter(String::isNotEmpty) }
                .filter { row ->
                    val ok =
                        row.size == 5 &&
                            Regex("[0-9]{1,4}\\.[0-9]{1,4}").matches(row[0]) &&
                            Regex(Regex.escape(row[0]) + "\\.0\\.[0-9]{1,6}").matches(row[1]) &&
                            hex.matches(row[2]) &&
                            Regex("[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}").matches(row[3]) &&
                            hex.matches(row[4])
                    if (!ok) problems += "gradle/atak-lines.txt: cannot read '${row.joinToString(" ")}'"
                    ok
                }
        val lines = rows.map { it[0] }
        val order = lines.map { line -> line.split('.').let { it[0].toInt() * 1000 + it[1].toInt() } }
        if (lines.isEmpty()) problems += "gradle/atak-lines.txt lists no line"
        if (order != order.sorted().distinct()) problems += "gradle/atak-lines.txt: list each line once, oldest first"
        val atakVersion =
            java.util
                .Properties()
                .apply { properties.reader().use(::load) }
                .getProperty("atakVersion")
        if (atakVersion !in lines.map { "$it.0" }) {
            problems += "gradle.properties: atakVersion $atakVersion is not a line in gradle/atak-lines.txt"
        }

        // takdev and the SDK come from the TAK repo in TPP's devkit build: trusted per line, never beyond the lines.
        val xml = metadata.readText()
        mapOf("atak-connected-test" to rows.map { it[1] }.toSet(), "atak-gradle-takdev" to rows.map { it[3] }.toSet())
            .forEach { (name, want) ->
                val have = Regex("""name="$name" version="([0-9.]+)"/>""").findAll(xml).map { it.groupValues[1] }.toSet()
                (want - have).forEach { problems += "gradle/verification-metadata.xml: no trust line for $name $it" }
                (have - want).forEach { problems += "gradle/verification-metadata.xml: $name $it is trusted, but no line uses it" }
            }
        val artifacts =
            listOf("common" to "api", "common" to "javadoc") +
                listOf("odk", "release", "sdk").flatMap { group -> listOf("apk", "coreRules", "mapping").map { group to it } } +
                listOf("release" to "keystore")
        for (line in lines) {
            val version = line.replace(".", "\\.") + """\.0\.[0-9]+([.-].*)?"""
            for ((group, name) in artifacts) {
                val trust = """<trust group="com\.atakmap\.app\.civ\.$group" name="$name" version="$version" regex="true"/>"""
                if (trust !in xml) problems += "gradle/verification-metadata.xml: no trust line for ATAK $line's $group $name"
            }
        }
        Regex("""version="([0-9]+)\\\.([0-9]+)\\\.0\\\.""")
            .findAll(xml)
            .map { "${it.groupValues[1]}.${it.groupValues[2]}" }
            .toSet()
            .minus(lines.toSet())
            .forEach { problems += "gradle/verification-metadata.xml: trust lines for ATAK $it, which gradle/atak-lines.txt does not list" }

        // Each shipped line's main.jar is swept into the deny rules, and the record names that main.jar.
        val swept =
            Regex("""^# Swept: ATAK ([0-9]+\.[0-9]+), main\.jar ([0-9.]+),""", RegexOption.MULTILINE)
                .findAll(rules.readText())
                .associate { it.groupValues[1] to it.groupValues[2] }
        for (row in rows) {
            if (swept[row[0]] != row[1]) problems += "gradle/class-scan-rules.txt: no sweep record for ATAK ${row[0]}, main.jar ${row[1]}"
        }
        (swept.keys - lines.toSet()).forEach {
            problems += "gradle/class-scan-rules.txt: a sweep record for ATAK $it, which is not shipped"
        }

        if (problems.isNotEmpty()) {
            throw GradleException("ATAK lines (MAINTAINING.md, ATAK lines):\n" + problems.joinToString("\n") { "  $it" })
        }
    }
}
tasks.check { dependsOn(checkAtakLines) }

val ktlint by configurations.creating
dependencies {
    ktlint(libs.ktlint.cli) {
        attributes { attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL)) }
    }
}
val ktlintPatterns = listOf("**/src/**/*.kt", "**/*.kts", "!**/build/**", "!.gradle-home/**")
val ktlintCheck by tasks.registering(JavaExec::class) {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks Kotlin style."
    classpath = ktlint // a hash-verified Maven artifact, not a downloaded script
    mainClass = "com.pinterest.ktlint.Main"
    args(ktlintPatterns)
}
tasks.check { dependsOn(ktlintCheck) }
tasks.register<JavaExec>("ktlintFormat") {
    description = "Fixes Kotlin style."
    classpath = ktlint
    mainClass = "com.pinterest.ktlint.Main"
    args(listOf("--format") + ktlintPatterns)
}
