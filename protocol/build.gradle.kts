// Generated Java + Kotlin classes for proto/ (D3). Shared by the server and extension services (D9).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.protobuf)
}

kotlin { jvmToolchain(21) }

sourceSets {
    main { proto { srcDir("$rootDir/proto") } }
}

dependencies {
    api(libs.protobuf.java)
    api(libs.protobuf.kotlin)
    api(libs.protobuf.java.util)
}

protobuf {
    protoc { artifact = libs.protoc.get().toString() }
    generateProtoTasks {
        all().configureEach { builtins { create("kotlin") } }
    }
}
