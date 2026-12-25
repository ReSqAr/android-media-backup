plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(project(":s3"))
    implementation(testFixtures(project(":core")))
}

application {
    mainClass.set("mediabackup.probe.MainKt")
}
