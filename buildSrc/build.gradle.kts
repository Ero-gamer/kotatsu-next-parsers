plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.korte)
    implementation(libs.simplexml)
    implementation("org.ow2.asm:asm:9.11.1")
    implementation(libs.kotlinx.coroutines.core)
}
