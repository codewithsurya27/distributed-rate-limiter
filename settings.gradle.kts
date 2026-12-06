rootProject.name = "distributed-rate-limiter"

include("core", "gateway", "loadtest", "spring-boot-starter", "spring-demo")
project(":spring-demo").projectDir = file("examples/spring-demo")
