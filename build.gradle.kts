import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.maven.publish) apply false
}

allprojects {
    group = "io.github.happyx94"
    version = providers.gradleProperty("VERSION_NAME").getOrElse("0.1.0-SNAPSHOT")
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            explicitApi()
            jvmToolchain(17)
            // Keep the kotlin-stdlib floor at what OkHttp 5 already needs.
            coreLibrariesVersion = "2.1.21"
            compilerOptions {
                // Unique META-INF/*.kotlin_module name; the default would clash with other io.github.happyx94 libraries.
                moduleName.set("ratehdr-${project.name}")
                apiVersion.set(KotlinVersion.KOTLIN_2_1)
                languageVersion.set(KotlinVersion.KOTLIN_2_1)
                jvmTarget.set(JvmTarget.JVM_11)
                freeCompilerArgs.addAll("-Xjdk-release=11", "-Xsuppress-version-warnings")
            }
        }
        // --release, not -source/-target, so javac also checks calls against the Java 11 API.
        tasks.withType<JavaCompile>().configureEach {
            options.release.set(11)
        }
        // -PtestJdk=11 runs the tests on that JDK, to check the jars really work on the oldest
        // supported Java. The JDK must be installed where Gradle can find it.
        val testJdk = providers.gradleProperty("testJdk").orNull
            ?.let { it.toIntOrNull() ?: error("testJdk must be a number, got $it") }
        val toolchains = extensions.getByType<JavaToolchainService>()
        tasks.withType<Test>().configureEach {
            if (testJdk != null) {
                javaLauncher.set(toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(testJdk)) })
                systemProperty("ratehdr.testJdk", testJdk.toString())
            }
            testLogging {
                events("passed", "skipped", "failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral()
            if (providers.gradleProperty("signingInMemoryKey").isPresent) {
                signAllPublications()
            }
            coordinates("io.github.happyx94", "ratehdr-${project.name}", version.toString())
            pom {
                name.set("ratehdr-${project.name}")
                description.set(project.description)
                url.set("https://github.com/happyx94/ratehdr-kotlin")
                inceptionYear.set("2026")
                licenses {
                    license {
                        name.set("The Apache Software License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("happyx94")
                        name.set("Lu Labs (happyx94)")
                        url.set("https://github.com/happyx94")
                    }
                }
                organization {
                    name.set("Lu Labs")
                    url.set("https://github.com/happyx94")
                }
                scm {
                    url.set("https://github.com/happyx94/ratehdr-kotlin")
                    connection.set("scm:git:git://github.com/happyx94/ratehdr-kotlin.git")
                    developerConnection.set("scm:git:ssh://git@github.com/happyx94/ratehdr-kotlin.git")
                }
                issueManagement {
                    system.set("GitHub")
                    url.set("https://github.com/happyx94/ratehdr-kotlin/issues")
                }
            }
        }
    }
}
