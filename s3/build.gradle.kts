plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(project(":core"))
    implementation(libs.okhttp)
    // XmlPullParser is part of the Android platform; on the JVM kxml2 provides it.
    implementation(libs.kxml2)
    testImplementation(libs.testcontainers)
}
dependencies { testImplementation(testFixtures(project(":core"))) }
