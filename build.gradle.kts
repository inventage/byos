//https://docs.gradle.org/current/kotlin-dsl/index.html
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import nu.studer.gradle.jooq.JooqEdition
import nu.studer.gradle.jooq.JooqGenerate


plugins {
    kotlin("jvm") version "2.5.0"
    id("nu.studer.jooq") version "10.2.1"
    id("io.spring.dependency-management") version "1.1.7"
    kotlin("plugin.spring") version "2.5.0"
    `maven-publish`
}

java.sourceCompatibility = JavaVersion.VERSION_17

val projectVersion: String by lazy {
    project.findProperty("version")?.toString() ?: "1.0.0"
}

repositories {
    mavenCentral()
}

// Spring Boot 3.5 manages Testcontainers 1.x; the 2.x artifacts used here need the matching core.
extra["testcontainers.version"] = "2.0.5"
// Kotlin libraries the published jar depends on. Kept at the language level set in compilerOptions below.
val kotlinLibrariesVersion = "2.2.0"
// Keep jOOQ in line with the committed generated classes; Spring Boot 3.5 would pull in 3.19.
extra["jooq.version"] = "3.17.6"

// Import the Spring Boot BOM directly. The Spring Boot Gradle plugin calls Gradle APIs that Gradle 11 removes,
// and this library has no use for bootJar.
// Without this, the BOM pins Kotlin artifacts, the compiler's build tools included, to an older Kotlin release.
extra["kotlin.version"] = getKotlinPluginVersion()
dependencyManagement {
    imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:3.5.16")
    }
}

dependencies {
    jooqGenerator("org.postgresql:postgresql:42.2.27")

    implementation("org.postgresql:postgresql:42.2.27")
    implementation("org.jooq:jooq:3.17.6")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinLibrariesVersion")
    implementation("com.graphql-java:graphql-java:21.5")

    testImplementation(kotlin("test"))
    testImplementation("org.springframework.boot:spring-boot-starter-graphql")
    testImplementation("org.springframework.boot:spring-boot-starter-web")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework:spring-webflux")
    testImplementation("org.springframework.graphql:spring-graphql-test")
    testImplementation("org.junit.platform:junit-platform-launcher")
    testImplementation("org.testcontainers:testcontainers-postgresql")
}

//https://docs.gradle.org/current/userguide/publishing_maven.html

sourceSets {
    create("integrationTest") {
        java.srcDir("src/integration-test/java")
        java.srcDir("src/integration-test/java-generated")
        kotlin.srcDir("src/integration-test/kotlin")
        resources {
            srcDir("src/integration-test/resources")
            // Only what the Testcontainers setup needs; application.properties and the GraphQL schema
            // stay off the classpath as before.
            include("META-INF/**", "full_dump.sql")
        }
        compileClasspath += sourceSets["main"].output + configurations["testRuntimeClasspath"]
        runtimeClasspath += output + compileClasspath
    }

    main {
        java {
            srcDir("src/main/java")
        }
        kotlin {
            srcDir("src/main/kotlin")
        }
    }
    test {
        java {
            srcDir("src/test/java")
        }
        kotlin {
            srcDir("src/test/kotlin")
        }
    }
}

tasks.register<Test>("integrationTest") {
    description = "Runs integration tests."
    group = "verification"

    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    useJUnitPlatform()

    shouldRunAfter(tasks.test)
}

// produces byos-sources.jar in build/libs
val sourcesJar = tasks.register<Jar>("sourcesJar") {
    archiveClassifier.set("sources")
    from(sourceSets.getByName("main").java.srcDirs)
    from(sourceSets.getByName("main").kotlin.srcDirs)
}

tasks.assemble {
    dependsOn(sourcesJar)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = "com.inventage.graphql"
            artifactId = "byos"
            version = projectVersion
            from(components["java"])
        }
    }
    repositories {
        maven {
            name = "Nexus"
            url = uri("https://nexus3.inventage.com/repository/inventage-projectware-maven-staging/")
            credentials {
                username = System.getenv("NEXUS_USERNAME")
                password = System.getenv("NEXUS_PASSWORD")
            }
        }
    }
}

tasks.jar {
    exclude("db/**")
}

kotlin {
    // The stdlib carries its own metadata version, so the published dependency on it has to match the pin below.
    coreLibrariesVersion = kotlinLibrariesVersion
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xjdk-release=17")
        // Spring reads parameter names at runtime, so keep them in the class files.
        javaParameters.set(true)
        jvmTarget.set(JvmTarget.JVM_17)
        // Kotlin compilers read metadata at most one version newer than their own, so 2.5 metadata would lock out
        // consumers below Kotlin 2.4. 2.2 is the oldest level the 2.5 compiler still accepts.
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
    }
}

// The build runs on newer JDKs, but consumers may still be on 17: fail on any API missing there.
tasks.withType<JavaCompile> {
    options.release.set(17)
    options.compilerArgs.add("-parameters")
}

tasks.withType<Test> {
    useJUnitPlatform()
}
jooq {
    version.set("3.17.6")
    edition.set(JooqEdition.OSS)

    configurations {
        create("main") {
            jooqConfiguration.apply {
                logging = org.jooq.meta.jaxb.Logging.DEBUG

                jdbc.apply {
                    driver = "org.postgresql.Driver"
                    // Set to the throwaway container's URL when generateJooq runs.
                    url = ""
                    user = "postgres"
                    password = "postgres"
                }
                generator.apply {
                    name = "org.jooq.codegen.JavaGenerator"
                    // The jOOQ plugin writes 3.19 defaults; 3.17 generated RecordN/RowN types by default.
                    generate.apply {
                        isRecordsImplementingRecordN = true
                    }
                    database.apply {
                        name = "org.jooq.meta.postgres.PostgresDatabase"
                        inputSchema = "public"
                        includes = ".*"
                        excludes = ""
                    }
                    target.apply {
                        packageName = "db.jooq.generated"
                        directory = "${project.projectDir}/src/integration-test/java-generated"
                    }
                }
            }
        }
    }
}


val jooqOutputDir = File("${project.projectDir}/src/integration-test/java-generated")

val sakilaDatabase = gradle.sharedServices.registerIfAbsent("sakilaDatabase", SakilaDatabase::class) {
    parameters.dumpFile.set(layout.projectDirectory.file("src/integration-test/resources/full_dump.sql"))
}

tasks.named<JooqGenerate>("generateJooq") {
    onlyIf {
        val exists = jooqOutputDir.exists() && jooqOutputDir.list()?.isNotEmpty() == true
        if (exists) {
            println("JOOQ classes already exist, skipping generation.")
        }
        !exists
    }
    usesService(sakilaDatabase)
    val jdbc = jooq.configurations.getByName("main").jooqConfiguration.jdbc
    doFirst {
        jdbc.url = sakilaDatabase.get().jdbcUrl
    }
}

tasks.named("build") {
    dependsOn("generateJooq")
}

