plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.jooq)
    application
}

kotlin { jvmToolchain(21) }

application { mainClass = "me.startupme.orbits.MainKt" }

dependencies {
    implementation(project(":protocol"))
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.forwarded.header)
    implementation(libs.ktor.server.metrics.micrometer)
    implementation(libs.micrometer.prometheus)
    implementation(libs.aws.s3) { exclude(group = "software.amazon.awssdk", module = "apache-client"); exclude(group = "software.amazon.awssdk", module = "netty-nio-client") }
    implementation(libs.aws.url.connection.client)
    implementation(libs.angus.mail)
    implementation(libs.aws.sesv2) { exclude(group = "software.amazon.awssdk", module = "apache-client"); exclude(group = "software.amazon.awssdk", module = "netty-nio-client") }
    implementation(libs.jooq)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.hikari)
    implementation(libs.postgresql)
    implementation(libs.logback)
    jooqCodegen(libs.jooq.meta.extensions)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.greenmail)
}

// jOOQ classes are generated from the Flyway migrations by parsing the DDL; no database needed at build time.
val generatedJooq = layout.buildDirectory.dir("generated-src/jooq")
jooq {
    configuration {
        generator {
            database {
                name = "org.jooq.meta.extensions.ddl.DDLDatabase"
                inputSchema = "PUBLIC"
                outputSchemaToDefault = true
                properties {
                    property { key = "scripts"; value = "src/main/resources/db/migration/*.sql" }
                    property { key = "sort"; value = "flyway" }
                    property { key = "defaultNameCase"; value = "lower" }
                    property { key = "parseIgnoreComments"; value = "true" } // Postgres-only DDL between "[jooq ignore start/stop]"
                }
            }
            target {
                packageName = "me.startupme.orbits.db"
                directory = generatedJooq.get().asFile.path
            }
        }
    }
}
sourceSets.main { java.srcDir(generatedJooq) }
tasks.named("compileKotlin") { dependsOn("jooqCodegen") }
tasks.named("compileJava") { dependsOn("jooqCodegen") }

tasks.test {
    useJUnitPlatform()
    environment("ORBITS_TEST_DB_URL", System.getenv("ORBITS_TEST_DB_URL") ?: "jdbc:postgresql://localhost:5432/orbits")
    environment("ORBITS_TEST_S3_ENDPOINT", System.getenv("ORBITS_TEST_S3_ENDPOINT") ?: "http://localhost:8333")
}

// The admin console's API reference shows the schema this server was built with.
val protoDir = rootProject.layout.projectDirectory.dir("proto/orbits/v1")
tasks.processResources {
    inputs.dir(protoDir)
    from(protoDir) { include("*.proto"); into("admin/proto") }
    val out = destinationDir
    val names = protoDir.asFile.listFiles { f -> f.name.endsWith(".proto") }!!.map { it.name }.sorted()
    doLast { out.resolve("admin/proto/index.txt").writeText(names.joinToString("\n")) }
}
