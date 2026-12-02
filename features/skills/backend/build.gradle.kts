plugins {
    id("dstu.kotlin.library")
}

dependencies {
    api(project(":features:skills:api"))
    api(project(":core:common"))
    testImplementation(libs.junit)
}

tasks.test { useJUnit() }
