import com.diffplug.spotless.Provisioner
import com.diffplug.spotless.java.GoogleJavaFormatStep
import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.plugins.signing.SigningExtension
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import java.net.URLEncoder
import java.util.Properties

buildscript {
    configurations.classpath {
        resolutionStrategy.activateDependencyLocking()
        resolutionStrategy.eachDependency {
            if (requested.group == "com.google.guava" && requested.name == "guava") {
                useVersion(providers.gradleProperty("buildGuavaVersion").get())
                because("GHSA-xxph-c9ww-hj94 affects the original build-plugin dependency")
            }
        }
    }
}

plugins {
    base
    jacoco
    alias(libs.plugins.spotless)
    alias(libs.plugins.sonarqube)
    alias(libs.plugins.cyclonedx)
}

group = "io.github.vladislavsolodki"
version = if (providers.gradleProperty("releaseCandidate").isPresent) "1.0.0" else "1.0.0-SNAPSHOT"

check(Runtime.version().feature() == 25 && System.getProperty("java.vendor").contains("Azul")) {
    "Run Gradle on Azul Zulu 25. Set JAVA_HOME to the Azul Zulu 25 installation."
}

val testJavaVersion = providers.gradleProperty("testJavaVersion").map {
    it.toIntOrNull()?.takeIf { version -> version == 21 || version == 25 }
        ?: error("testJavaVersion must be 21 or 25")
}.orElse(25)

val java25 = 25
val java21 = 21
val jacocoVersion = libs.versions.jacoco.get()
val formatterVersion = libs.versions.google.java.format.get()
val junitBom = libs.junit.bom
val junitJupiter = libs.junit.jupiter
val junitLauncher = libs.junit.launcher
val testImagesFile = layout.projectDirectory.file("gradle/test-images.properties")
val testImages = Properties().apply {
    load(providers.fileContents(testImagesFile).asText.get().reader())
}
val verificationRepository = layout.buildDirectory.dir(
    if (version.toString().endsWith("-SNAPSHOT")) "verification-repository/snapshot"
    else "verification-repository/release"
)
val prepareVerificationRepository = tasks.register<Delete>("prepareVerificationRepository") {
    group = "verification"
    description = "Clears the selected local repository before staging fresh verification artifacts."
    delete(verificationRepository)
}
val publishedModules = subprojects.sortedBy { it.name }
val primaryTests = mutableListOf<TaskProvider<Test>>()
val integrationTests = mutableListOf<TaskProvider<Test>>()
val compatibilityTests = mutableListOf<TaskProvider<Test>>()
val moduleCoverage = mutableListOf<TaskProvider<JacocoReport>>()
val formatterDependencies = configurations.dependencyScope("formatter")
val formatterClasspath = configurations.resolvable("formatterClasspath") {
    extendsFrom(formatterDependencies.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    add(formatterDependencies.name, libs.java.formatter)
    add(formatterDependencies.name, "com.google.guava:guava:${providers.gradleProperty("buildGuavaVersion").get()}")
}

/** Uses the locked, inventoried formatter classpath in place of Spotless's separate resolution. */
fun formatterStep() = GoogleJavaFormatStep.create(
    formatterVersion,
    Provisioner { transitively, coordinates ->
        check(transitively && coordinates.toList() == listOf("com.google.googlejavaformat:google-java-format:$formatterVersion")) {
            "Unexpected dependency request from the configured Java formatter"
        }
        formatterClasspath.get().files
    }
)

spotless {
    java {
        target("gradle/testing/**/*.java")
        addStep(formatterStep())
    }
}

allprojects {
    dependencyLocking {
        lockAllConfigurations()
    }
}

subprojects {
    group = rootProject.group
    version = rootProject.version
    apply(plugin = "java-library")
    apply(plugin = "jacoco")
    apply(plugin = "maven-publish")
    apply(plugin = "com.diffplug.spotless")

    extensions.configure<JacocoPluginExtension> {
        toolVersion = jacocoVersion
    }

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(java25))
            vendor.set(JvmVendorSpec.AZUL)
        }
        withSourcesJar()
        withJavadocJar()
    }
    tasks.withType<Javadoc>().configureEach {
        (options as StandardJavadocDocletOptions).apply {
            encoding = "UTF-8"
            addBooleanOption("Xdoclint:all", true)
            addBooleanOption("Werror", true)
            addBooleanOption("notimestamp", true)
            addStringOption("-release", java21.toString())
        }
    }
    tasks.named<Jar>("javadocJar") {
        from(rootProject.layout.projectDirectory.dir("docs")) {
            include("*.md", "api-1.0.0.txt", "assets/consumer-evidence.json")
            into("guides")
            filesMatching("*.md") {
                filter { line: String ->
                    line.replace("](../", "](https://github.com/vladislavsolodki/interleavekit/blob/main/")
                }
            }
        }
    }
    tasks.withType<Jar>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        from(rootProject.layout.projectDirectory.file("LICENSE")) {
            into("META-INF")
        }
    }

    val javaToolchains = extensions.getByType<JavaToolchainService>()
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(java21)
        options.encoding = "UTF-8"
        doFirst {
            val compiler = javaCompiler.get().metadata
            check(compiler.languageVersion.asInt() == 25 && compiler.vendor.contains("Azul")) {
                "Compilation requires Azul Zulu 25"
            }
            logger.lifecycle("Compiler for ${path}: ${compiler.vendor} ${compiler.javaRuntimeVersion}")
        }
    }

    extensions.configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            target("src/*/java/**/*.java")
            addStep(formatterStep())
        }
    }

    val sources = extensions.getByType<SourceSetContainer>()
    val mainSources = sources.named("main")
    val unitSources = sources.named("test")
    val workerLimit = 1
    val commonRuntimeTest = rootProject.layout.projectDirectory.dir("gradle/testing/java")
    unitSources.configure { java.srcDir(commonRuntimeTest) }

    dependencies {
        "testImplementation"(platform(junitBom))
        "testImplementation"(junitJupiter)
        "testRuntimeOnly"(junitLauncher)
    }

    /** Keeps test evidence separate by suite and actual Azul runtime. */
    fun Test.configureRuntime(version: Provider<Int>, suite: String) {
        val launcher = javaToolchains.launcherFor {
            languageVersion.set(version.map(JavaLanguageVersion::of))
            vendor.set(JvmVendorSpec.AZUL)
        }
        javaLauncher.set(launcher)
        useJUnitPlatform()
        maxHeapSize = "512m"
        maxParallelForks = workerLimit
        failOnNoDiscoveredTests.set(true)
        reports.junitXml.outputLocation.set(version.flatMap {
            layout.buildDirectory.dir("test-results/$suite/java$it")
        })
        reports.html.outputLocation.set(version.flatMap {
            layout.buildDirectory.dir("reports/tests/$suite/java$it")
        })
        val executionData = version.flatMap {
            layout.buildDirectory.file("jacoco/$suite-java$it.exec")
        }
        extensions.configure<JacocoTaskExtension> {
            destinationFile = executionData.get().asFile
        }
        systemProperty("interleavekit.testJavaVersion", version.get())
        testLogging {
            events("failed", "skipped")
            exceptionFormat = TestExceptionFormat.FULL
        }
        doFirst {
            val runtime = javaLauncher.get().metadata
            check(runtime.languageVersion.asInt() == version.get() && runtime.vendor.contains("Azul")) {
                "Tests require Azul Zulu ${version.get()}"
            }
            logger.lifecycle("Test runtime for $path: ${runtime.vendor} ${runtime.javaRuntimeVersion}")
        }
    }

    primaryTests += tasks.named<Test>("test") {
        configureRuntime(testJavaVersion, "test")
    }

    compatibilityTests += tasks.register<Test>("compatibilityTest") {
        group = "verification"
        description = "Runs unit tests on Azul Zulu 21."
        testClassesDirs = unitSources.get().output.classesDirs
        classpath = unitSources.get().runtimeClasspath
        configureRuntime(providers.provider { java21 }, "compatibilityTest")
    }

    if (name != "interleavekit-core") {
        val integration = sources.create("integrationTest") {
            compileClasspath += mainSources.get().output
            runtimeClasspath += mainSources.get().output
            java.srcDir(commonRuntimeTest)
            java.srcDir(rootProject.layout.projectDirectory.dir("gradle/testing/integration"))
        }
        configurations.named(integration.implementationConfigurationName) {
            extendsFrom(configurations.getByName("testImplementation"))
        }
        configurations.named(integration.runtimeOnlyConfigurationName) {
            extendsFrom(configurations.getByName("testRuntimeOnly"))
        }
        configurations.named(integration.compileClasspathConfigurationName) {
            extendsFrom(configurations.getByName("api"), configurations.getByName("implementation"))
        }
        configurations.named(integration.runtimeClasspathConfigurationName) {
            extendsFrom(configurations.getByName("runtimeOnly"))
        }
        val rootlessSocket = providers.environmentVariable("XDG_RUNTIME_DIR")
            .map { File(it, "podman/podman.sock") }
            .filter { it.exists() }
            .map { "unix://${it.absolutePath}" }
        val strategy = providers.environmentVariable("DOCKER_HOST").orElse(
            rootlessSocket.filter { !File("/var/run/docker.sock").exists() }
        )
        integrationTests += tasks.register<Test>("integrationTest") {
            group = "verification"
            description = "Runs the required integration tests against isolated containers."
            testClassesDirs = integration.output.classesDirs
            classpath = integration.runtimeClasspath
            configureRuntime(providers.provider { java25 }, "integrationTest")
            outputs.upToDateWhen { false }
            outputs.doNotCacheIf("External container state is not a Gradle task input") { true }
            inputs.file(testImagesFile)
            for (key in listOf("postgres", "kafka", "ryuk", "tiny")) {
                systemProperty("interleavekit.image.$key", testImages.getProperty(key))
            }
            val dockerHost = strategy.orNull
            if (dockerHost != null) {
                environment("DOCKER_HOST", dockerHost)
            }
            if (dockerHost != null && dockerHost == rootlessSocket.orNull) {
                environment("TESTCONTAINERS_RYUK_DISABLED", "true")
            }
            environment("TESTCONTAINERS_RYUK_CONTAINER_IMAGE", testImages.getProperty("ryuk"))
            environment("TESTCONTAINERS_TINYIMAGE_CONTAINER_IMAGE", testImages.getProperty("tiny"))
            shouldRunAfter(tasks.named("test"))
        }
    }
    sonar {
        properties {
            property("sonar.tests", listOf("src/test/java", "src/integrationTest/java").filter {
                file(it).isDirectory
            })
            val analyzedTests = listOfNotNull(unitSources.get(), sources.findByName("integrationTest"))
            property("sonar.java.test.binaries", analyzedTests.flatMap { it.output.classesDirs.files })
            property("sonar.java.test.libraries", analyzedTests.flatMap { it.compileClasspath.files }
                .filter { it.exists() }.distinct())
        }
    }

    moduleCoverage += tasks.register<JacocoReport>("moduleCoverage") {
        group = "verification"
        description = "Generates this module's coverage reports from the required tests."
        sourceSets(mainSources.get())
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
    }

    extensions.configure<PublishingExtension> {
        publications.create<MavenPublication>("library") {
            from(components["java"])
            pom {
                name.set(project.name)
                description.set("InterleaveKit checkpoint-controlled concurrency testing library")
                url.set("https://github.com/vladislavsolodki/interleavekit")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
                developers {
                    developer {
                        id.set("vladislavsolodki")
                        url.set("https://github.com/vladislavsolodki")
                    }
                }
                scm {
                    url.set("https://github.com/vladislavsolodki/interleavekit")
                    connection.set("scm:git:https://github.com/vladislavsolodki/interleavekit.git")
                    developerConnection.set("scm:git:ssh://git@github.com/vladislavsolodki/interleavekit.git")
                }
            }
        }
        repositories.maven {
            name = "verification"
            url = verificationRepository.get().asFile.toURI()
        }
    }

    tasks.withType<PublishToMavenRepository>().configureEach {
        if (name == "publishLibraryPublicationToVerificationRepository") {
            mustRunAfter(prepareVerificationRepository)
        }
    }

    if (providers.gradleProperty("signRelease").isPresent) {
        check(rootProject.version == "1.0.0") { "Signing requires -PreleaseCandidate" }
        apply(plugin = "signing")
        extensions.configure<SigningExtension> {
            val privateKey = providers.environmentVariable("INTERLEAVEKIT_SIGNING_KEY").orNull
            require(!privateKey.isNullOrBlank()) { "Set INTERLEAVEKIT_SIGNING_KEY" }
            useInMemoryPgpKeys(privateKey, providers.environmentVariable("INTERLEAVEKIT_SIGNING_PASSWORD").orNull)
            sign(extensions.getByType<PublishingExtension>().publications)
        }
        tasks.withType<org.gradle.plugins.signing.Sign>().configureEach {
            notCompatibleWithConfigurationCache("Keeps signing keys outside the configuration cache")
        }
    }

    tasks.named("check") {
        dependsOn(tasks.named("spotlessCheck"))
    }
}

if (integrationTests.size > 1) {
    integrationTests.zipWithNext().forEach { (first, second) ->
        second.configure { mustRunAfter(first) }
    }
}

val integrationTest = tasks.register("integrationTest") {
    group = "verification"
    description = "Runs all required Kafka and PostgreSQL integration tests."
    dependsOn(integrationTests)
}

val verifyUnit = tasks.register<Exec>("verifyUnit") {
    group = "verification"
    description = "Checks that all required unit tests passed."
    dependsOn(primaryTests)
    commandLine(
        "python3", "scripts/check-reports.py", "tests",
        *publishedModules.map { "${it.name}/build/test-results/test/java${testJavaVersion.get()}" }.toTypedArray()
    )
}

val verifyIntegration = tasks.register<Exec>("verifyIntegration") {
    group = "verification"
    description = "Checks that all required integration tests passed."
    dependsOn(integrationTest)
    commandLine(
        "python3", "scripts/check-reports.py", "tests",
        *publishedModules.filter { it.name != "interleavekit-core" }.map {
            "${it.name}/build/test-results/integrationTest/java25"
        }.toTypedArray()
    )
}

val quickCheck = tasks.register("quickCheck") {
    group = "verification"
    description = "Checks formatting, compiles and runs unit tests without external services."
    dependsOn(verifyUnit, tasks.named("spotlessCheck"), subprojects.map { it.tasks.named("spotlessCheck") })
}

val compatibilityCheck = tasks.register<Exec>("compatibilityCheck") {
    group = "verification"
    description = "Runs all unit tests on Azul Zulu 21."
    dependsOn(compatibilityTests)
    commandLine(
        "python3", "scripts/check-reports.py", "tests",
        *publishedModules.map { "${it.name}/build/test-results/compatibilityTest/java21" }.toTypedArray()
    )
}

val coverageInputs = files(
    primaryTests.map { provider ->
        provider.map { it.extensions.getByType<JacocoTaskExtension>().destinationFile!! }
    },
    integrationTests.map { provider ->
        provider.map { it.extensions.getByType<JacocoTaskExtension>().destinationFile!! }
    }
)

val validateCoverageInputs = tasks.register<Exec>("validateCoverageInputs") {
    group = "verification"
    description = "Validates execution data from the required tests for coverage reporting."
    dependsOn(verifyUnit, verifyIntegration)
    inputs.files(coverageInputs)
    doFirst {
        check(testJavaVersion.get() == java25) { "Coverage requires -PtestJavaVersion=25" }
    }
    argumentProviders.add(CommandLineArgumentProvider { coverageInputs.files.map { it.absolutePath } })
    commandLine("python3", "scripts/check-reports.py", "execution")
}

moduleCoverage.forEach { report ->
    report.configure {
        dependsOn(validateCoverageInputs)
        executionData(coverageInputs)
    }
}

val coverageReport = tasks.register<JacocoReport>("coverageReport") {
    group = "verification"
    description = "Generates aggregate and module coverage for current Java 25 tests."
    dependsOn(validateCoverageInputs, moduleCoverage)
    executionData(coverageInputs)
    for (module in publishedModules) {
        sourceSets(module.extensions.getByType<SourceSetContainer>().getByName("main"))
    }
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}

val coverageCheck = tasks.register<Exec>("coverageCheck") {
    group = "verification"
    description = "Enforces module and aggregate line and branch coverage."
    dependsOn(coverageReport)
    commandLine(
        "python3", "scripts/check-reports.py", "coverage",
        "build/reports/jacoco/coverageReport/coverageReport.xml",
        *publishedModules.map {
            "${it.name}/build/reports/jacoco/moduleCoverage/moduleCoverage.xml"
        }.toTypedArray()
    )
}

val verifyPublication = tasks.register<Exec>("verifyPublication") {
    group = "verification"
    description = "Checks the artifacts and metadata of the local verification publication."
    dependsOn(prepareVerificationRepository)
    dependsOn(publishedModules.map {
        it.tasks.withType<PublishToMavenRepository>().matching { task ->
            task.name == "publishLibraryPublicationToVerificationRepository"
        }
    })
    commandLine("python3", "scripts/check-reports.py", "publication", verificationRepository.get().asFile, version.toString())
}

val captureApi = providers.gradleProperty("captureApi").isPresent
val apiJars = publishedModules.associateWith { it.tasks.named<Jar>("jar") }
val verifyApi = tasks.register<Exec>("verifyApi") {
    group = "verification"
    description = "Compares public Java signatures with the release compatibility baseline."
    dependsOn(apiJars.values)
    val baseline = if (captureApi) layout.buildDirectory.file("reports/api-1.0.0.txt").get().asFile
        else layout.projectDirectory.file("docs/api-1.0.0.txt").asFile
    doFirst {
        if (captureApi) baseline.parentFile.mkdirs()
    }
    commandLine(
        "python3", "scripts/api-baseline.py", if (captureApi) "capture" else "verify", baseline,
        java.io.File(System.getProperty("java.home"), "bin/javap"),
        *apiJars.values.map { it.get().archiveFile.get().asFile }.toTypedArray()
    )
}

val writeDependencyInventory = tasks.register("writeDependencyInventory") {
    group = "verification"
    description = "Records exact resolved dependency and build-plugin coordinates."
    val output = layout.buildDirectory.file("reports/security/dependency-inventory.json")
    outputs.file(output)
    outputs.upToDateWhen { false }
    notCompatibleWithConfigurationCache("Inspects resolved project and plugin configurations")
    doLast {
        val inventory = sortedMapOf<String, List<String>>()
        /** Resolves both metadata and artifact files so incomplete inventories fail verification. */
        fun record(owner: Project, label: String, configuration: Configuration) {
            val resolution = configuration.incoming.resolutionResult
            val unresolved = resolution.allDependencies.filterIsInstance<UnresolvedDependencyResult>()
            check(unresolved.isEmpty()) {
                "Unresolved dependencies in ${owner.path}:$label: ${unresolved.map { it.failure.message }}"
            }
            configuration.incoming.artifacts.artifactFiles.files
            inventory["${owner.path}:$label"] = resolution.allComponents
                .mapNotNull { it.id as? ModuleComponentIdentifier }
                .map {
                    val encodedVersion = URLEncoder.encode(it.version, Charsets.UTF_8).replace("+", "%20")
                    "pkg:maven/${it.group}/${it.module}@$encodedVersion"
                }
                .distinct()
                .sorted()
        }
        for (owner in rootProject.allprojects) {
            owner.configurations.filter { it.isCanBeResolved }.forEach {
                record(owner, it.name, it)
            }
            record(owner, "buildscript-classpath", owner.buildscript.configurations.getByName("classpath"))
        }
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText(JsonOutput.prettyPrint(JsonOutput.toJson(inventory)) + "\n")
        }
    }
}

val securityCheck = tasks.register<Exec>("securityCheck") {
    group = "verification"
    description = "Scans the resolved dependency inventory and pinned images with current databases."
    dependsOn(tasks.named("cyclonedxBom"), writeDependencyInventory)
    commandLine("bash", "scripts/security.sh")
}

val fullCheck = tasks.register("fullCheck") {
    group = "verification"
    description = "Runs the complete Java 25 build, tests, packaging, and security checks."
    dependsOn(quickCheck, coverageCheck, verifyPublication, verifyApi, securityCheck)
}

val sonarReport = layout.buildDirectory.file("sonar/report-task.txt")

sonar {
    properties {
        property("sonar.projectKey", "interleavekit")
        property("sonar.host.url", "http://localhost:9002")
        property("sonar.qualitygate.wait", "true")
        property("sonar.qualitygate.timeout", providers.gradleProperty("sonarGateTimeout").orElse("300").get())
        property("sonar.scanner.metadataFilePath", sonarReport.get().asFile.absolutePath)
        property("sonar.gradle.skipCompile", "true")
    }
}

tasks.named("sonar") {
    dependsOn(coverageReport)
    mustRunAfter(fullCheck, compatibilityCheck)
    notCompatibleWithConfigurationCache("Keeps SonarQube scanner authentication outside cached configuration")
    doFirst {
        check(!System.getenv("SONAR_TOKEN").isNullOrBlank()) {
            "Set SONAR_TOKEN in the environment for analysis of the existing InterleaveKit project."
        }
        val report = sonarReport.get().asFile
        java.nio.file.Files.deleteIfExists(report.toPath())
    }
}

val sonarAnalysis = tasks.register<Exec>("sonarAnalysis") {
    group = "verification"
    description = "Submits current coverage and verifies the exact analysis and overall SonarQube metrics."
    dependsOn(tasks.named("sonar"))
    commandLine("python3", "scripts/check-sonar.py", sonarReport.get().asFile)
    notCompatibleWithConfigurationCache("Keeps SonarQube authentication outside cached configuration")
}

tasks.register("sonarCheck") {
    group = "verification"
    description = "Runs full local verification and submits a fresh SonarQube analysis."
    dependsOn(fullCheck, compatibilityCheck, sonarAnalysis)
}

tasks.named("check") {
    dependsOn(quickCheck)
}
