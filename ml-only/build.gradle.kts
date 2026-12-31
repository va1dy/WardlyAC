import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    java
    id("com.gradleup.shadow")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
    disableAutoTargetJvm()
}

repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
    grimPublicArtifacts()
    maven("https://repo.codemc.io/repository/maven-releases/")
    maven("https://repo.codemc.io/repository/maven-snapshots/")
    mavenCentral()
}

dependencies {
    compileOnly(libs.paper.api)
    implementation(libs.packetevents.spigot) {
        exclude(group = "net.kyori", module = "adventure-api")
        exclude(group = "net.kyori", module = "adventure-key")
        exclude(group = "net.kyori", module = "adventure-text-minimessage")
        exclude(group = "net.kyori", module = "adventure-text-serializer-gson")
        exclude(group = "net.kyori", module = "adventure-text-serializer-legacy")
        exclude(group = "net.kyori", module = "adventure-text-serializer-plain")
        exclude(group = "net.kyori", module = "examination-api")
        exclude(group = "net.kyori", module = "examination-string")
    }
}

tasks {
    withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.release.set(17)
    }

    named<ShadowJar>("shadowJar") {
        archiveFileName.set("wardlyac-ml.jar")
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        relocate("com.github.retrooper.packetevents", "ac.wardly.ml.shaded.packetevents")
        relocate("io.github.retrooper.packetevents", "ac.wardly.ml.shaded.io.packetevents")
        exclude("META-INF/services/javax.annotation.processing.Processor")
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
        mergeServiceFiles()
    }

    build {
        dependsOn(shadowJar)
    }
}
