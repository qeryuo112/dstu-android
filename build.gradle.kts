import com.deepstudent.buildlogic.quality.DstuCoverageExtension
import org.gradle.api.GradleException
import java.math.BigDecimal
import java.math.RoundingMode

plugins {
    id("dstu.architecture")
    id("dstu.coverage") apply false
    alias(libs.plugins.spotless)
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

data class CoverageProperty(val value: String, val line: Int)

val coverageConfigPath = "config/quality/coverage.properties"
val coverageFile = rootProject.file(coverageConfigPath)
fun coverageConfigFailure(line: Int, key: String, reason: String): Nothing =
    throw GradleException("DSTU_COVERAGE_CONFIG_INVALID file=$coverageConfigPath line=$line key=$key reason=$reason")

val coverageProperties = linkedMapOf<String, CoverageProperty>()
coverageFile.readLines().forEachIndexed { index, source ->
    val line = index + 1
    val text = source.trim()
    if (text.isNotEmpty() && !text.startsWith("#") && !text.startsWith("!")) {
        val separator = text.indexOf('=')
        if (separator < 1) coverageConfigFailure(line, text.ifEmpty { "<empty>" }, "expected key=value")
        val key = text.substring(0, separator).trim()
        val value = text.substring(separator + 1).trim()
        if (key.isEmpty()) coverageConfigFailure(line, "<empty>", "property key is empty")
        if (coverageProperties.containsKey(key)) coverageConfigFailure(line, key, "duplicate property")
        if (key != "scope" && key != "minimum" && !key.matches(Regex("baseline\\.[a-zA-Z0-9_-]+(?:\\.[a-zA-Z0-9_-]+)*"))) {
            coverageConfigFailure(line, key, "unknown property")
        }
        coverageProperties[key] = CoverageProperty(value, line)
    }
}

fun requiredCoverageProperty(key: String): CoverageProperty =
    coverageProperties[key] ?: coverageConfigFailure(0, key, "required property is missing")

val scopeProperty = requiredCoverageProperty("scope")
val coverageProjects = scopeProperty.value.split(',').map(String::trim)
if (coverageProjects.any(String::isEmpty)) coverageConfigFailure(scopeProperty.line, "scope", "empty scope entry")
if (coverageProjects.distinct().size != coverageProjects.size) {
    coverageConfigFailure(scopeProperty.line, "scope", "duplicate scope entry")
}

val minimumProperty = requiredCoverageProperty("minimum")
if (!minimumProperty.value.matches(Regex("\\d+(?:\\.\\d+)?"))) {
    coverageConfigFailure(minimumProperty.line, "minimum", "invalid numeric value")
}
val coverageMinimum = minimumProperty.value.toBigDecimal()
if (coverageMinimum <= BigDecimal.ZERO || coverageMinimum > BigDecimal.ONE) {
    coverageConfigFailure(minimumProperty.line, "minimum", "expected a ratio in (0,1]")
}
if (coverageMinimum < BigDecimal("0.60")) {
    coverageConfigFailure(minimumProperty.line, "minimum", "must be at least 0.60")
}

val coverageBaselines = linkedMapOf<String, BigDecimal>()
coverageProperties.filterKeys { it.startsWith("baseline.") }.forEach { (key, property) ->
    val module = ":" + key.removePrefix("baseline.").replace('.', ':')
    val match = Regex("(\\d+)/(\\d+)").matchEntire(property.value)
        ?: coverageConfigFailure(property.line, key, "invalid numeric value; expected covered/total")
    val covered = match.groupValues[1].toBigInteger()
    val total = match.groupValues[2].toBigInteger()
    if (covered <= java.math.BigInteger.ZERO || total <= java.math.BigInteger.ZERO || covered > total) {
        coverageConfigFailure(property.line, key, "expected a coverage ratio in (0,1]")
    }
    coverageBaselines[module] = BigDecimal(covered).divide(BigDecimal(total), 4, RoundingMode.DOWN)
}

coverageProjects.forEach { module ->
    if (findProject(module) == null) coverageConfigFailure(scopeProperty.line, "scope", "unregistered module $module")
}
coverageBaselines.forEach { (module, _) ->
    if (module !in coverageProjects) {
        val key = "baseline.${module.removePrefix(":").replace(':', '.')}"
        coverageConfigFailure(coverageProperties.getValue(key).line, "baseline", "module outside scope $module")
    }
}
val coverageThresholds = coverageProjects.associateWith { module -> coverageBaselines[module] ?: coverageMinimum }
val coverageTaskProjects = coverageProjects.filter { module ->
    val candidate = findProject(module)
    val buildScript = candidate?.file("build.gradle.kts")?.takeIf { it.isFile }?.readText().orEmpty()
    val isJvm = buildScript.contains("id(\"dstu.kotlin.library\")")
    val isAndroid = Regex("""id\("dstu.android.(?:application|library)"\)""").containsMatchIn(buildScript)
    candidate != null && isJvm && !isAndroid && candidate.file("src/test").isDirectory
}

val verifyCoverageScope = tasks.register<Exec>("verifyCoverageScope") {
    group = "verification"
    description = "Checks the explicit JaCoCo scope against all JVM unit-test modules and locked floors."
    commandLine("node", "tools/ci/modules.mjs")
}

subprojects {
    if (path in coverageTaskProjects) {
        pluginManager.apply("dstu.coverage")
        extensions.configure(DstuCoverageExtension::class.java) {
            minimum.set(coverageThresholds.getValue(path))
        }
        tasks.configureEach {
            if (name in setOf("test", "requireCoverageData", "jacocoTestReport", "jacocoTestCoverageVerification")) {
                dependsOn(verifyCoverageScope)
            }
        }
    }
}

// A fixed pre-formatting baseline also checks committed files on main/tag builds.
// Comparing with origin/main would silently skip the just-pushed commit.
val spotlessRatchet = providers.gradleProperty("dstu.spotless.ratchet")
    .orElse(providers.fileContents(layout.projectDirectory.file("config/quality/format-baseline.txt")).asText.map(String::trim))
    .get()
logger.lifecycle("[dstu.quality] spotlessRatchet=$spotlessRatchet")

val verifyModuleRegistry = tasks.register("verifyModuleRegistry") {
    group = "verification"
    description = "Checks explicit module includes and JaCoCo scope against actual build modules."
    dependsOn(verifyCoverageScope)
}

spotless {
    encoding("UTF-8")
    ratchetFrom(spotlessRatchet)
    kotlin {
        target("**/*.kt")
        targetExclude(
            "**/build/**",
            "**/.gradle/**",
            "**/.kotlin/**",
            "**/node_modules/**",
            "logs/**",
            "third_party/**",
        )
        ktlint(libs.versions.ktlint.get())
            .setEditorConfigPath(rootProject.file(".editorconfig").absolutePath)
    }
    kotlinGradle {
        target("**/*.gradle.kts")
        targetExclude(
            "**/build/**",
            "**/.gradle/**",
            "**/.kotlin/**",
            "**/node_modules/**",
            "logs/**",
            "third_party/**",
        )
        ktlint(libs.versions.ktlint.get())
            .setEditorConfigPath(rootProject.file(".editorconfig").absolutePath)
    }
}

tasks.register("coverageReport") {
    group = "verification"
    description = "Generates JaCoCo reports for the explicit quality coverage scope."
    dependsOn(verifyCoverageScope)
    dependsOn(coverageTaskProjects.map { "$it:jacocoTestReport" })
}

tasks.register("verifyCoverage") {
    group = "verification"
    description = "Enforces the explicit JaCoCo line-coverage gate."
    dependsOn(verifyCoverageScope)
    dependsOn(coverageTaskProjects.map { "$it:jacocoTestCoverageVerification" })
}

tasks.register("qualityGate") {
    group = "verification"
    description = "Runs formatting, build-logic tests, architecture, complexity and coverage gates."
    dependsOn(
        verifyModuleRegistry,
        "spotlessCheck",
        "coverageReport",
        "verifyCoverage",
        "verifyDstu",
        gradle.includedBuild("build-logic").task(":check"),
    )
}

tasks.named("verifyComplexity") {
    dependsOn(gradle.includedBuild("build-logic").task(":checkstyleJavaComplexity"))
}

listOf("prepareDstuArchitectureScan", "verifyArchitectureSources", "verifyComplexityPsi", "detektDstu").forEach { name ->
    tasks.named(name) { dependsOn(":core:design:generateDesignTokens") }
}

listOf("prepareDstuArchitectureScan", "verifyArchitectureSources", "verifyComplexityPsi", "detektDstu").forEach { name ->
    tasks.named(name) { dependsOn(":engines:terminal:prepareTerminalSources") }
}
