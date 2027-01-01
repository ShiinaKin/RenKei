plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(ktorLibs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    id("co.uzzu.dotenv.gradle") version "4.0.0"
}

group = "io.sakurasou.renkei"
version = "1.0.0-SNAPSHOT"

application {
    mainClass = "io.ktor.server.cio.EngineMain"
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(ktorLibs.serialization.kotlinx.json)
    implementation(ktorLibs.server.auth)
    implementation(ktorLibs.server.auth.jwt)
    implementation(ktorLibs.server.cachingHeaders)
    implementation(ktorLibs.server.callId)
    implementation(ktorLibs.server.callLogging)
    implementation(ktorLibs.server.cio)
    implementation(ktorLibs.server.compression)
    implementation(ktorLibs.server.config.yaml)
    implementation(ktorLibs.server.contentNegotiation)
    implementation(ktorLibs.server.statusPages)
    implementation(ktorLibs.server.core)
    implementation(ktorLibs.server.requestValidation)
    implementation(ktorLibs.server.websockets)

    implementation(ktorLibs.client.core)
    implementation(ktorLibs.client.cio)
    implementation(ktorLibs.client.serialization)

    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.dao)
    implementation(libs.exposed.json)
    implementation(libs.exposed.migration.jdbc)
    implementation(libs.exposed.kotlin.datetime)

    implementation(libs.hikari)
    implementation(libs.sqlite)

    implementation(libs.logback.classic)
    implementation(libs.netty.codec.http3)
    implementation(libs.netty.codec.native.quic)
    runtimeOnly("io.netty:netty-codec-native-quic:${libs.versions.netty.get()}:linux-x86_64")
    runtimeOnly("io.netty:netty-codec-native-quic:${libs.versions.netty.get()}:linux-aarch_64")
    runtimeOnly("io.netty:netty-codec-native-quic:${libs.versions.netty.get()}:osx-aarch_64")
    implementation(libs.ucasoft.ktorSimpleCache)
    implementation(libs.ucasoft.ktorSimpleMemoryCache)

    testImplementation(kotlin("test"))
    testImplementation(libs.netty.pkitesting)
    testImplementation(ktorLibs.client.mock)
    testImplementation(ktorLibs.client.websockets)
    testImplementation(ktorLibs.server.testHost)
}
