extension {
    name = "extensions/extension.mpe"
}

android {
    namespace = "com.n2k02.ytmvpn"

    defaultConfig {
        minSdk = 26
    }
}

dependencies {
    compileOnly(project(":extensions:extension:stub"))
    testImplementation("junit:junit:4.13.2")
}
