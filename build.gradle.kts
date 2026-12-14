plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.composeHotReload) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.ktor) apply false
    alias(libs.plugins.mavenPublish) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.dokka)
}

// Binary-compatibility validation is suspended on the v2 branch — every
// milestone intentionally breaks the (unreleased) public API. Re-enable and
// regenerate the api/ dumps at R8 (docs/V2_REALISM_REWRITE.md).

subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    // Generated sources are excluded from linting via .editorconfig
    // ([**/build/generated/**/*.kt] ktlint = disabled) — the plugin-level
    // filter { } DSL does not reliably apply to KMP source sets.

    // Documentation is generated for the published library modules only.
    if (name.startsWith("spatial-")) {
        apply(plugin = "org.jetbrains.dokka")
    }
}

// Aggregated HTML docs for all library modules: ./gradlew :dokkaGenerate
// (output in build/dokka/html).
dependencies {
    dokka(project(":spatial-core"))
    dokka(project(":spatial-engine"))
    dokka(project(":spatial-engine-arcore"))
    dokka(project(":spatial-engine-arkit"))
    dokka(project(":spatial-scene"))
    dokka(project(":spatial-dsl"))
    dokka(project(":spatial-compose"))
    dokka(project(":spatial-render"))
    dokka(project(":spatial-render-filament"))
    dokka(project(":spatial-tracking"))
    dokka(project(":spatial-tracking-arcore"))
}
