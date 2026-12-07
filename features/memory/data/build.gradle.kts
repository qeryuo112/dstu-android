plugins { id("dstu.kotlin.library") }

dependencies {
    api(project(":features:memory:api"))
    implementation(project(":features:notes:api"))
    testImplementation(libs.junit)
}

tasks.test { useJUnit() }
