plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// Screenshots for comparing with the design: gradle :app:recordPaparazziDebug -Pshots
val shots = providers.gradleProperty("shots").isPresent
if (shots) apply(plugin = "app.cash.paparazzi")

val about = groovy.json.JsonSlurper().parse(rootProject.file("../version.json")) as Map<*, *>

android {
    namespace = "app.flash"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.flash"
        minSdk = 31
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "${about["version"]}"
        buildConfigField("int", "APP_BUILD", "${about["build"]}")
    }
    signingConfigs {
        create("release") {
            System.getenv("KEYSTORE_PATH")?.let { p ->
                storeFile = file(p)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "flash"
                keyPassword = storePassword
            }
        }
    }
    buildTypes { release { isMinifyEnabled = false; if (System.getenv("KEYSTORE_PATH") != null) signingConfig = signingConfigs.getByName("release") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    lint { checkReleaseBuilds = false }
    if (shots) sourceSets["test"].java.srcDir("src/shots/java")
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
