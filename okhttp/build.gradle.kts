plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.maven.publish)
}

description = "OkHttp interceptor that retries 429 and 503 responses after the wait the rate limit headers ask for."

dependencies {
    api(project(":core"))
    api(libs.okhttp)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testImplementation(libs.mockwebserver)
    testRuntimeOnly(libs.junit5.launcher)
}

tasks.test {
    useJUnitPlatform()
}
