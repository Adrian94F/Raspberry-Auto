plugins {
    kotlin("jvm")
    id("com.google.protobuf")
    `java-library`
}

java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
protobuf {
    protoc { artifact = "com.google.protobuf:protoc:4.37.0" }
    generateProtoTasks { all().configureEach { builtins { named("java") { option("lite") } } } }
}
dependencies {
    api("com.google.protobuf:protobuf-javalite:4.37.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
