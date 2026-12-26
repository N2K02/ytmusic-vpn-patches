extension {
    name = "extensions/extension.mpe"
}

android {
    namespace = "com.n2k02.ytmvpn"

    defaultConfig {
        minSdk = 26
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    compileOnly(project(":extensions:extension:stub"))
    testImplementation(project(":extensions:extension:stub"))
    testImplementation("junit:junit:4.13.2")
    // Runs the settings page without a phone.
    testImplementation("org.robolectric:robolectric:4.14.1")
}
