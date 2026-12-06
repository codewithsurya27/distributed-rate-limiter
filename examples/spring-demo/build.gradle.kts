plugins {
    application
}

repositories {
    mavenCentral()
}

val springBoot = "org.springframework.boot:spring-boot-dependencies:4.2.0"

dependencies {
    implementation(platform(springBoot))
    implementation(project(":spring-boot-starter"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
}

application {
    mainClass.set("dev.ratelimit.demo.DemoApplication")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all,-processing", "-parameters"))
}
