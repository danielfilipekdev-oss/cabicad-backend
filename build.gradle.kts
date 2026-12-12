plugins {
    kotlin("jvm") version "2.2.20"
    kotlin("plugin.spring") version "2.2.20"
    id("org.springframework.boot") version "3.5.6"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "pl.cabicad"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    // HTML of the manufacturers' decor pages (catalog sync)
    implementation("org.jsoup:jsoup:1.21.2")
    // WebP decor images (Swiss Krono) – an ImageIO reader
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.12.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // no syncs with the manufacturers' sites while testing (EggerCatalogSync, KronospanCatalogSync)
    systemProperty("cabicad.catalog.egger-sync.enabled", "false")
    systemProperty("cabicad.catalog.kronospan-sync.enabled", "false")
    systemProperty("cabicad.catalog.swisskrono-sync.enabled", "false")
    systemProperty("cabicad.catalog.pfleiderer-sync.enabled", "false")
}
