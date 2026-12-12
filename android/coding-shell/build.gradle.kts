plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.meow.projects.shell"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.meow.projects.template"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
