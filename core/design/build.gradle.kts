plugins {
    id("dstu.android.library")
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.deepstudent.design"
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    sourceSets {
        getByName("main").java.srcDir(layout.buildDirectory.dir("generated/s1Design/kotlin"))
        getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/s1Design/mainAssets"))
        getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("generated/s1Design/androidTestAssets"))
    }
}

val generateDesignTokens by tasks.registering(Exec::class) {
    val root = rootProject.projectDir
    val output = layout.buildDirectory.dir("generated/s1Design")
    inputs.files(root.resolve("config/design/tokens.baseline.json"), root.resolve("config/design/brand.baseline.json"))
    inputs.file(root.resolve("config/stages/s1-design-source.json"))
    inputs.files(
        root.resolve("config/publication/build-inputs/design-icons.json"),
        root.resolve("config/publication/build-inputs/AGPL-3.0-or-later.txt"),
        root.resolve("config/publication/build-inputs/MIT.txt"),
    )
    inputs.files(fileTree(root.resolve("tools/s1")) { include("design-*.mjs") })
    outputs.dir(output)
    commandLine("node", root.resolve("tools/s1/design-generate.mjs"), output.get().asFile)
}

tasks.named("preBuild") { dependsOn(generateDesignTokens) }

tasks.register<Exec>("verifyDesignTokens") {
    val root = rootProject.projectDir
    inputs.files(root.resolve("config/design/tokens.baseline.json"), root.resolve("config/design/brand.baseline.json"))
    inputs.file(root.resolve("config/stages/s1-design-source.json"))
    inputs.files(
        root.resolve("config/publication/build-inputs/design-icons.json"),
        root.resolve("config/publication/build-inputs/AGPL-3.0-or-later.txt"),
        root.resolve("config/publication/build-inputs/MIT.txt"),
    )
    inputs.files(fileTree(root.resolve("tools/s1")) { include("design-*.mjs") })
    commandLine("node", root.resolve("tools/s1/design-public-verify.mjs"))
}

dependencies {
    api(platform(libs.compose.bom))
    api(libs.compose.ui)
    api(libs.compose.material3)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.androidx.activity.compose)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.junit)
}
