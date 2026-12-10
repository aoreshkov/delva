// Published multiplatform library modules, the counterpart of delva.library: explicit API mode, ABI validation, and a
// signed Maven publication per target plus the root one that carries the Gradle module metadata, each with sources
// and KDoc. A consumer depends on the root coordinate. The JVM jar is a named JPMS module, which the module declares in
// `src/jvmMain/java/module-info.java` (JavaModule.kt).
//
// Publishing (see project/RELEASING.md): `publishToMavenLocal` for a local try-out, and the root's stage task of the
// module's release train (ReleaseTrain.kt) for the signed bundle that goes to Maven Central's Portal.

import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    id("delva.kotlin-multiplatform")
    `maven-publish`
    signing
    id("org.jetbrains.dokka")
}

extensions.configure<KotlinMultiplatformExtension> {
    explicitApi()
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()
}

requirePublishedByATrain()

// Source links point at the release tag of the module's train, so the KDoc matches the released source; snapshots
// link to main.
val sourceRef = version.toString().let { if (it.endsWith("-SNAPSHOT")) "main" else "${releaseTrain.tagPrefix}$it" }
dokka {
    moduleName = project.name
    dokkaSourceSets.configureEach {
        val sourceSet = name
        sourceLink {
            localDirectory = layout.projectDirectory.dir("src/$sourceSet/kotlin")
            remoteUrl("https://github.com/aoreshkov/delva/blob/$sourceRef/${project.name}/src/$sourceSet/kotlin")
            remoteLineSuffix = "#L"
        }
    }
}

// Maven Central requires a javadoc artifact for every publication; for Kotlin that's the rendered KDoc.
val javadocJar = tasks.register<Jar>("javadocJar") {
    group = LifecycleBasePlugin.BUILD_GROUP
    description = "Packages the rendered KDoc as the -javadoc artifact."
    archiveClassifier = "javadoc"
    from(tasks.named("dokkaGeneratePublicationHtml"))
}

// Only the licence: NOTICE is about code in the engine module.
tasks.withType<Jar>().configureEach {
    into("META-INF") {
        from(rootProject.layout.projectDirectory.file("LICENSE"))
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        artifact(javadocJar)
        pom { delvaDefaults(project) }
    }
    repositories {
        maven {
            name = "staging"
            url = uri(stagingRepository)
        }
    }
}

signing {
    signWhenKeyed(project, "publishAllPublicationsToStagingRepository", publishing.publications)
}

// Every sign task writes signatures next to the one javadoc jar, so each publish task has to wait for all of them.
tasks.withType<AbstractPublishToMaven>().configureEach {
    mustRunAfter(tasks.withType<Sign>())
}

val checkJavaModule = configureJavaModule(
    layout.projectDirectory.file("src/jvmMain/java/module-info.java").asFile,
    kotlinCompile = "compileKotlinJvm",
    javaCompile = "compileJvmMainJava",
    jar = "jvmJar",
    runtimeClasspath = "jvmRuntimeClasspath",
)

// Every public declaration has KDoc, and every published Kotlin library dependency is on the floor.
val checkPublicKDoc = registerCheckPublicKDoc()
val checkPublishedKotlin = registerCheckPublishedKotlin()
tasks.named("check") {
    dependsOn(checkPublicKDoc, checkPublishedKotlin, checkJavaModule)
}
