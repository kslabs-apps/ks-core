import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.attributes.Bundling
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment

// com.ks:utility: no code, only every standard-library helper, so an app that depends on it
// keeps building unchanged (specs/plan-modules.md, M3). A new helper is added here too.
// Never an engine (archive, file, PDF, media, playback, UI): those are separate builds an app
// includes only when it uses them (AST-038). `check` proves it on the resolved graphs below.
plugins {
    `java-library`
}

group = "com.ks"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(project(":utility-app-update"))
    api(project(":utility-lang"))
    api(project(":utility-theme"))
}

// ---- AST-038: the base stays small, a helper consumer gets only what it needs ------------------

// A base-only consumer: Java code calling each base helper, compiled against exactly the API an
// app sees through com.ks:utility (no engine is on that classpath, the graph check below says so).
val fixture: SourceSet = sourceSets.create("baseOnlyFixture")
configurations[fixture.implementationConfigurationName].extendsFrom(configurations.api.get())

/** A resolvable graph as an app's JVM runtime classpath would see it. */
fun runtimeGraph(name: String, vararg modules: String): Configuration =
    configurations.create(name) {
        isCanBeConsumed = false
        isCanBeResolved = true
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
            attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
        }
        modules.forEach { dependencies.add(project.dependencies.project(mapOf("path" to it))) }
    }

/**
 * Fails when a resolved graph holds anything outside its allow-list (group:name, a trailing `*`
 * allows a prefix), and writes each graph to build/reports/resolved-graphs/ for size reviews.
 */
abstract class CheckResolvedGraphs : DefaultTask() {
    @get:Internal
    abstract val roots: MapProperty<String, ResolvedComponentResult>

    @get:Input
    abstract val allowed: MapProperty<String, List<String>>

    @get:OutputDirectory
    abstract val reportDir: DirectoryProperty

    @TaskAction
    fun check() {
        val problems = mutableListOf<String>()
        for ((graph, root) in roots.get()) {
            val seen = sortedSetOf<String>()
            val queue = ArrayDeque(listOf(root))
            val visited = mutableSetOf<Any>()
            while (queue.isNotEmpty()) {
                val c = queue.removeFirst()
                if (!visited.add(c.id)) continue
                if (c != root) {
                    seen += when (val id = c.id) {
                        is ModuleComponentIdentifier -> "${id.group}:${id.module}"
                        is ProjectComponentIdentifier -> "com.ks:${id.projectName}"
                        else -> id.displayName
                    }
                }
                c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { queue += it.selected }
            }
            val allow = allowed.get().getValue(graph)
            val bad = seen.filterNot { m -> allow.any { a -> if (a.endsWith("*")) m.startsWith(a.dropLast(1)) else m == a } }
            if (bad.isNotEmpty()) problems += "$graph resolves what it must not: $bad"
            reportDir.file("$graph.txt").get().asFile.writeText(seen.joinToString("\n", postfix = "\n"))
            logger.info("$graph: ${seen.size} components")
        }
        if (problems.isNotEmpty()) throw GradleException(problems.joinToString("\n"))
    }
}

// What every Kotlin helper may bring: Kotlin's standard library and its annotations.
val kotlinRuntime = listOf("org.jetbrains.kotlin:kotlin-stdlib*", "org.jetbrains:annotations")
val graphs = mapOf(
    // The base: the three helpers, their internal JSON reader, Kotlin. No engine, ever.
    "base" to (configurations.runtimeClasspath.get() to
        listOf("com.ks:utility-app-update", "com.ks:utility-lang", "com.ks:utility-theme", "com.ks:utility-json") + kotlinRuntime),
    // A minimal consumer of one helper by its direct coordinates resolves only that helper's needs.
    "lang-only" to (runtimeGraph("langOnlyConsumer", ":utility-lang") to listOf("com.ks:utility-lang", "com.ks:utility-json") + kotlinRuntime),
    "app-update-only" to (runtimeGraph("appUpdateOnlyConsumer", ":utility-app-update") to listOf("com.ks:utility-app-update", "com.ks:utility-json") + kotlinRuntime),
    "theme-only" to (runtimeGraph("themeOnlyConsumer", ":utility-theme") to listOf("com.ks:utility-theme") + kotlinRuntime),
)

val checkResolvedGraphs = tasks.register<CheckResolvedGraphs>("checkResolvedGraphs") {
    group = "verification"
    description = "Checks that com.ks:utility and each helper resolve only their allowed dependencies (AST-038)."
    graphs.forEach { (name, pair) ->
        roots.put(name, pair.first.incoming.resolutionResult.rootComponent)
        allowed.put(name, pair.second)
    }
    reportDir.set(layout.buildDirectory.dir("reports/resolved-graphs"))
}

tasks.named("check") {
    dependsOn(checkResolvedGraphs, fixture.classesTaskName)
}
