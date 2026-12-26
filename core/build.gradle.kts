plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.maven.publish)
}

description = "Parse HTTP rate limit headers (Retry-After, IETF RateLimit, OpenAI, Anthropic, GitHub) into one shape. No dependencies besides the Kotlin standard library."

dependencies {
    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testRuntimeOnly(libs.junit5.launcher)
}

tasks.test {
    useJUnitPlatform()
}
