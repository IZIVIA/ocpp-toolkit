plugins {
    kotlin("jvm")
    `maven-publish`
}

coreProject()

dependencies {
    api("org.http4k:http4k-core:_")
    implementation("org.http4k:http4k-api-openapi:_")
    implementation("org.http4k:http4k-server-undertow:_")

    api(project(":ocpp-soap"))
    api(project(":ocpp-transport"))
    api(project(":operation-information"))
    api(project(":utils"))

    testImplementation(project(":ocpp-1-6-soap"))
    testImplementation(kotlin("test-junit"))
    testImplementation("ch.qos.logback:logback-classic:_")
}

java {
    withJavadocJar()
    withSourcesJar()
}

publishing {
    publications {
        named<MavenPublication>("maven") {
            groupId = project.group.toString()
            artifactId = "ocpp-transport-soap"
            version = project.version.toString()

            from(components["java"])

            pom {
                name.set("OCPP Transport SOAP")
                artifactId = "ocpp-transport-soap"
                description.set("OCPP Transport SOAP")
            }
        }
    }
}
