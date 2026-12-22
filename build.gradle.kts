import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.javadoc.Javadoc
import org.gradle.api.tasks.testing.Test
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion

abstract class VerifyNoRuntimeDependencies : DefaultTask() {
    @get:Input
    abstract val externalModules: ListProperty<String>

    @get:Input
    abstract val allowGlimt: Property<Boolean>

    @TaskAction
    fun verify() {
        val unexpected = externalModules.get().filterNot {
            allowGlimt.get() && it.startsWith("no.beint.glimt:")
        }
        check(unexpected.isEmpty()) {
            "$path has unexpected third-party runtime dependencies: ${unexpected.joinToString()}"
        }
    }
}

plugins {
    base
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}

val releaseVersion = providers.gradleProperty("releaseVersion").orElse("1.26.1").get()
val moduleTitles = mapOf(
    "skald-core" to "Skald Core",
    "skald-brotli" to "Skald Brotli",
    "skald-fonts" to "Skald Fonts",
    "skald-layout" to "Skald Layout",
    "skald-barcode" to "Skald Barcode",
    "skald-sign" to "Skald Sign",
    "skald-image" to "Skald Image",
    "skald-optimize-jxl" to "Skald Experimental JPEG XL Optimizer",
    "skald-optimize" to "Skald Optimize",
    "skald-optimize-jpegli" to "Skald Optimize JPEGli",
    "skald-label-sticker" to "Skald Clothing Sticker",
    "skald-label-shipping" to "Skald Shipping Label",
    "skald-invoice-no" to "Skald Norwegian Invoice",
    "skald-packing-slip-no" to "Skald Norwegian Packing Slip",
    "skald-reminder-no" to "Skald Norwegian Reminder",
    "skald-statement-no" to "Skald Norwegian Statement",
    "skald-receipt-no" to "Skald Norwegian Receipt",
    "skald-purchase-order-no" to "Skald Norwegian Purchase Order"
)
val moduleDescriptions = mapOf(
    "skald-brotli" to "Optional bounded native Brotli encoding and decoding for PDF 2.0 streams",
    "skald-core" to "Native PDF 2.0 writing, reading, custom fonts, prepared images, and composition",
    "skald-fonts" to "Lazily loaded Skald Sans faces for Skald PDF",
    "skald-layout" to "Flow layout and high-level document API for Skald PDF",
    "skald-barcode" to "Immutable EAN-13, UPC-A, Code 128, GS1-128, and QR symbols for Skald PDF",
    "skald-sign" to "Optional PKCS#7/CMS PAdES-B-B sealing for Skald PDF documents",
    "skald-optimize-jxl" to "Experimental JPEG XL encoding for received PDF images",
    "skald-image" to "Optional JDK and native decoding, scaling, and photo ingest for Skald PDF",
    "skald-optimize" to "Optional recompression of image XObjects already stored in a received PDF",
    "skald-optimize-jpegli" to "Optional JPEGli image encoder for Skald PDF optimization",
    "skald-label-sticker" to "93×35 mm clothing EAN-13 sticker print stock",
    "skald-label-shipping" to "100×150 mm shipping label with address and tracking",
    "skald-invoice-no" to "Opinionated Norwegian invoice theme (faktura, kreditnota, tilbud, ordrebekreftelse)",
    "skald-packing-slip-no" to "Norwegian packing slip and delivery note",
    "skald-reminder-no" to "Norwegian payment reminder and collection notice",
    "skald-statement-no" to "Norwegian statement of account",
    "skald-receipt-no" to "Norwegian A5 sales receipt",
    "skald-purchase-order-no" to "Norwegian purchase order"
)

allprojects {
    group = "no.beint.skaldpdf"
    version = releaseVersion
}

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "com.vanniktech.maven.publish")

    description = moduleDescriptions.getValue(name)

    repositories {
        mavenCentral()
    }

    extensions.configure<JavaPluginExtension> {
        toolchain.languageVersion.set(JavaLanguageVersion.of(27))
    }

    dependencies {
        // Named-module consumers must see the annotation module while javac
        // resolves our `requires static transitive` descriptors. It remains
        // absent from every runtime classpath.
        add("compileOnlyApi", "org.jspecify:jspecify:1.0.1")
        add("testImplementation", "org.jspecify:jspecify:1.0.1")
        add("testImplementation", platform("org.junit:junit-bom:6.1.3"))
        add("testImplementation", "org.junit.jupiter:junit-jupiter")
        add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<JavaCompile>().configureEach {
        options.release = 27
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    }

    tasks.withType<Javadoc>().configureEach {
        (options as StandardJavadocDocletOptions).addBooleanOption("Xdoclint:all,-missing", true)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        workingDir = rootProject.projectDir
        systemProperty("java.awt.headless", "true")
        outputs.doNotCacheIf("Tests write PDFs outside their declared outputs and read optional local inputs") { true }
    }

    val runtimeModules = configurations.getByName("runtimeClasspath")
        .incoming.resolutionResult.rootComponent.map { root ->
            val visited = mutableSetOf<ComponentIdentifier>()
            fun visit(component: ResolvedComponentResult) {
                if (visited.add(component.id)) {
                    component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach {
                        visit(it.selected)
                    }
                }
            }
            visit(root)
            visited.filterIsInstance<ModuleComponentIdentifier>()
                .map { "${it.group}:${it.module}:${it.version}" }.sorted()
        }
    val verifyNoRuntimeDependencies = tasks.register<VerifyNoRuntimeDependencies>("verifyNoRuntimeDependencies") {
        group = "verification"
        description = "Fails when production runtimeClasspath contains a third-party module"
        externalModules.set(runtimeModules)
        allowGlimt.set(project.name == "skald-optimize-jpegli")
    }

    tasks.named("check") {
        dependsOn(verifyNoRuntimeDependencies)
    }

    tasks.withType<Jar>().configureEach {
        from(rootProject.files("NOTICE", "LICENSE")) {
            into("META-INF")
        }
        manifest {
            attributes(
                "Implementation-Title" to moduleTitles.getValue(project.name),
                "Implementation-Version" to project.version
            )
        }
    }

    extensions.configure<MavenPublishBaseExtension>("mavenPublishing") {
        publishToMavenCentral()
        if (hasInMemorySigningKey()) {
            signAllPublications()
        }
        pom {
            name.set(moduleTitles.getValue(project.name))
            description.set(moduleDescriptions.getValue(project.name))
            inceptionYear.set("2026")
            url.set("https://github.com/beint-no/skald-pdf")
            licenses {
                license {
                    name.set("Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("repo")
                }
            }
            developers {
                developer {
                    id.set("beint-no")
                    name.set("Beint")
                    url.set("https://github.com/beint-no")
                }
            }
            scm {
                connection.set("scm:git:https://github.com/beint-no/skald-pdf.git")
                developerConnection.set("scm:git:ssh://git@github.com/beint-no/skald-pdf.git")
                url.set("https://github.com/beint-no/skald-pdf")
            }
        }
    }
}

fun Project.hasInMemorySigningKey(): Boolean {
    return providers.gradleProperty("signingInMemoryKey").orNull?.isNotBlank() == true
        || System.getenv("SIGNING_IN_MEMORY_KEY")?.isNotBlank() == true
        || System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey")?.isNotBlank() == true
}

tasks.named("build") {
    dependsOn(subprojects.map { it.tasks.named("build") })
}

tasks.register("printReleaseVersion") {
    val versionToPrint = releaseVersion
    doLast { println(versionToPrint) }
}
