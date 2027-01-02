import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

dependencies {
    implementation(project(":shared"))

    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutinesSwing)
    implementation(libs.filekit.dialogs)

    implementation(libs.compose.uiToolingPreview)

    testImplementation(libs.kotlin.test)
}

compose.desktop {
    application {
        mainClass = "com.kd5kma.blurayintegritychecker.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "com.kd5kma.blurayintegritychecker"
            packageVersion = "1.0.0"
        }
    }
}
