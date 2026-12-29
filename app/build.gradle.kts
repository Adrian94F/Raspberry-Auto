plugins { kotlin("jvm"); application }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
application { mainClass.set("projection.MainKt") }
tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir; standardInput = System.`in` }
dependencies {
    implementation(project(":aap"))
    testImplementation("junit:junit:4.13.2")
}
