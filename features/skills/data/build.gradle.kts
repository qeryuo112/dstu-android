plugins {
    id("dstu.kotlin.library")
}

dependencies {
    api(project(":features:skills:api"))
    api(project(":features:skills:backend"))
    api(project(":services:backup:api"))
    implementation(project(":core:common"))
    testImplementation(project(":platform:backupzip"))
    testImplementation("org.apache.commons:commons-compress:1.27.1")
    testImplementation(libs.junit)
}

tasks.test { useJUnit() }
