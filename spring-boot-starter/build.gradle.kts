plugins {
    `java-library`
}

repositories {
    mavenCentral()
}

val springBoot = "org.springframework.boot:spring-boot-dependencies:4.2.0"

dependencies {
    api(project(":core"))

    // The application brings Spring Boot itself; the starter only compiles against it.
    compileOnly(platform(springBoot))
    compileOnly("org.springframework.boot:spring-boot-autoconfigure")
    compileOnly("org.springframework:spring-webmvc")
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    // Optional integrations, used only when the application has them.
    compileOnly("io.micrometer:micrometer-core")
    compileOnly("org.springframework.boot:spring-boot-health")
    // Annotations used on Spring Boot's health types; only needed so the compiler can read them.
    compileOnly("com.fasterxml.jackson.core:jackson-annotations")
    annotationProcessor(platform(springBoot))
    annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")

    testImplementation(platform(springBoot))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar {
    archiveBaseName.set("ratelimit-spring-boot-starter")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
    // "processing" is left out: the configuration processor only claims some of Spring's annotations.
    options.compilerArgs.addAll(listOf("-Xlint:all,-processing", "-parameters"))
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
