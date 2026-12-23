import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.0.20"
    id("org.jetbrains.intellij.platform") version "2.1.0"
}

group = "com.eventconductor"
version = "0.10.1"

repositories {
    // The worker archetype from ~/.m2 (or -Dmaven.repo.local, which mavenLocal() below reads too) as a plain jar: its pom's packaging (maven-archetype) has Gradle look for a
    // .maven-archetype file in mavenLocal() and call the module missing.
    exclusiveContent {
        forRepository {
            maven {
                name = "localWorkerArchetype"
                url = uri(System.getProperty("maven.repo.local") ?: "${System.getProperty("user.home")}/.m2/repository")
                metadataSources { artifact() }
            }
        }
        filter { includeModule("io.mateu.workflow", "worker-archetype") }
    }
    mavenCentral()
    // The task-worker generator (worker-codegen) is built and installed from this repo's Maven
    // reactor, so the "Create task module/service" actions can reuse it — decision 16 keeps the
    // project templates in one place, and the JVM plugin calls that place directly.
    mavenLocal()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // Community edition is enough; JCEF ships with the platform.
        create(IntelliJPlatformType.IntellijIdeaCommunity, "2024.2.4")
        // JSON language + JSON-schema support (for the .ec schema provider).
        bundledModule("com.intellij.modules.json")
        // YAML support so .ec (parsed as YAML) gets highlighting + schema validation.
        bundledPlugin("org.jetbrains.plugins.yaml")
        // Java PSI for "go to / create the implementation of an ACTION" (optional at runtime: eventconductor-java.xml).
        bundledPlugin("com.intellij.java")
        // Headless platform tests (`./gradlew test`): file types, schema association, validation.
        testFramework(TestFrameworkType.Platform)
        // The Marketplace ZIP Signer `signPlugin` runs before `publishPlugin` (CI sets the
        // CERTIFICATE_CHAIN / PRIVATE_KEY / PRIVATE_KEY_PASSWORD it reads, see `signing` below).
        zipSigner()
    }
    // The single source of task-worker project templates and source generation. Resolved from the
    // local Maven repository (built with `mvn install` in the repo root); it brings jackson-databind
    // transitively, which the actions use to parse a .ectask.
    implementation("io.mateu.workflow:worker-codegen:1.0-SNAPSHOT")
    // "New EventConductor Worker": the worker archetype's templates (a resources-only jar, packaging maven-archetype),
    // rendered by Velocity as mvn archetype:generate would, without Maven
    implementation("io.mateu.workflow:worker-archetype:1.0-SNAPSHOT@jar")
    implementation("org.apache.velocity:velocity-engine-core:2.5") {
        exclude(group = "org.slf4j")   // the IDE has its own SLF4J
    }
    // SnakeYAML is bundled with the YAML plugin this plugin already depends on, so it is on the
    // classpath at runtime; compileOnly lets the actions parse a YAML .ectask without shipping a
    // second copy.
    compileOnly("org.yaml:snakeyaml:2.2")

    // The platform test framework is JUnit 4 based (BasePlatformTestCase) and needs opentest4j.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "242"
            untilBuild = provider { null }
        }
    }
    // Pure-Kotlin plugin: skip the (Java NotNull) bytecode instrumentation step.
    instrumentCode = false

    // This plugin contributes no settings pages, so the task finds nothing to index and says so
    // ("No searchable options found") on every build. It also starts a headless IDE against the
    // same sandbox, which fails outright while a runIde instance is open — building the plugin
    // should not require closing the IDE you are testing it in.
    buildSearchableOptions = false

    // `./gradlew publishPlugin` — reads secrets from the environment (set by CI).
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
    // JetBrains Marketplace requires signed plugins for API uploads. Provide a certificate
    // chain + private key (see https://plugins.jetbrains.com/docs/intellij/plugin-signing.html).
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
}

kotlin {
    // IntelliJ 2024.2 targets JDK 21.
    jvmToolchain(21)
}

java {
    // Compile against JDK 21 too, so `java`-plugin tasks match the Kotlin toolchain and the daemon
    // (pinned to 21 in gradle/gradle-daemon-jvm.properties) — the build no longer depends on which
    // JDK happens to be the machine default.
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

// Copy the shared graph + form-editor bundles and the JSON schemas from the main repo into plugin
// resources, so the plugin ships the current components. Runs before resources are processed.
val syncBundle by tasks.registering(Copy::class) {
    val repo = rootProject.projectDir.resolve("../..")
    from(repo.resolve("modules/workflow-engine/src/main/resources/META-INF/resources/eventconductor/workflow-graph.js"))
    from(repo.resolve("modules/forms-engine/src/main/resources/META-INF/resources/eventconductor/form-editor.js"))
    into(layout.projectDirectory.dir("src/main/resources/webview"))
}
// The connector pack, for the graph editor's data mapping, with an index a jar can be read by.
val syncConnectors by tasks.registering(Copy::class) {
    val repo = rootProject.projectDir.resolve("../..")
    val pack = repo.resolve("modules/connectors/src/main/resources/connectors")
    from(pack) { include("*.ecconnector", "*.connector.yaml", "*.connector.yml") }
    into(layout.projectDirectory.dir("src/main/resources/connectors"))
    val index = layout.projectDirectory.file("src/main/resources/connectors/index.txt").asFile
    doLast {
        val names = pack.listFiles()?.map { it.name }?.filter { it.endsWith(".ecconnector") || it.endsWith(".connector.yaml") || it.endsWith(".connector.yml") }?.sorted() ?: emptyList()
        index.writeText(names.joinToString("\n") + "\n")
    }
}

val syncSchema by tasks.registering(Copy::class) {
    val repo = rootProject.projectDir.resolve("../..")
    from(repo.resolve("modules/workflow-engine/src/main/resources/workflow-definition-schema.json")) {
        rename { "ec.schema.json" }
    }
    from(repo.resolve("modules/workflow-engine/src/main/resources/cron-schema.json")) {
        rename { "cron.schema.json" }
    }
    from(repo.resolve("modules/workflow-engine/src/main/resources/events-schema.json")) {
        rename { "events.schema.json" }
    }

    from(repo.resolve("modules/rule-engine/src/main/resources/rule-schema.json")) {
        rename { "rule.schema.json" }
    }
    from(repo.resolve("modules/forms-engine/src/main/resources/form-schema.json")) {
        rename { "form.schema.json" }
    }
    from(repo.resolve("modules/shared/src/main/resources/task-contract-schema.json")) {
        rename { "task.schema.json" }
    }
    into(layout.projectDirectory.dir("src/main/resources/schema"))
}

tasks.named("processResources") {
    dependsOn(syncBundle, syncSchema, syncConnectors)
}

// Manual testing helper: open a project on start with
// `./gradlew runIde -PecOpenProject=/absolute/path/to/project`. No-op without the property.
tasks.named<org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask>("runIde") {
    providers.gradleProperty("ecOpenProject").orNull?.let { projectPath ->
        argumentProviders.add(org.gradle.process.CommandLineArgumentProvider { listOf(projectPath) })
    }
}

/** The IDE this plugin is built against, and its version: e2e/run.sh starts that same one (or, off Linux, its Linux build). */
tasks.register("idePath") {
    val path = provider { intellijPlatform.platformPath.toString() }
    val ideVersion = provider { intellijPlatform.productInfo.version }
    doLast {
        println("ide=" + path.get())
        println("version=" + ideVersion.get())
    }
}
