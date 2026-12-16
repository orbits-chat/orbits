// 10k-connection load generator (build order step 1). Not shipped with the server.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin { jvmToolchain(21) }

application { mainClass = "me.startupme.orbits.load.MainKt" }

dependencies {
    implementation(project(":protocol"))
    implementation(libs.ktor.client.cio)
    implementation(libs.postgresql)
    implementation(libs.hdrhistogram)
}
