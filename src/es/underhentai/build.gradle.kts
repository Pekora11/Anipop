import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "UnderHentai"
    versionCode = 2
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "es"
        name = "UnderHentai"
        id = 6843653112000000801L
        baseUrl = "https://www.underhentai.net"
        versionId = 1
    }
}

dependencies {
    implementation(project(":lib:luluextractor"))
    implementation(project(":lib:universalextractor"))
}
