plugins {
    id("dstu.kotlin.library")
}

dependencies {
    api(project(":services:tools:api"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnit()
}
