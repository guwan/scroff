// =====================================================================
// Scroff Server - Build Script (Kotlin DSL)
// Spring Boot 3.3.5 + Java 21 + Thymeleaf + JPA + MariaDB
// =====================================================================

plugins {
    java
    id("org.springframework.boot") version "3.3.5"
    id("io.spring.dependency-management") version "1.1.6"
}

group = "com.scroff"
version = "1.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

// 仓库由 settings.gradle.kts 的 PREFER_SETTINGS 模式集中管理

dependencies {
    // Web (含 Tomcat)
    implementation("org.springframework.boot:spring-boot-starter-web")

    // Thymeleaf
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")

    // Bean Validation
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // JPA + MariaDB
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    runtimeOnly("org.mariadb.jdbc:mariadb-java-client:3.4.1")

    // Lombok：编译期生成 getter/setter
    compileOnly("org.projectlombok:lombok:1.18.34")
    annotationProcessor("org.projectlombok:lombok:1.18.34")

    // Apache POI：设备批量导入的 Excel 模板生成与解析
    implementation("org.apache.poi:poi-ooxml:5.3.0")

    // WebSocket：远程控制页的 H.264 视频流转发 + 控制指令双向通道
    implementation("org.springframework.boot:spring-boot-starter-websocket")

    // 测试
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 显示每个用例结果（默认只汇总）
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}

// Spring Boot fat jar
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveBaseName.set("scroff-server")
    archiveVersion.set("")
    archiveClassifier.set("")
}
