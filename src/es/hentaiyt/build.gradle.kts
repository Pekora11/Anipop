import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "HentaiYT"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "es"
        name = "HentaiYT"
        id = 6843653112000000001L
        baseUrl = "https://hentaiyt.pro"
        versionId = 1
    }
}

dependencies {
    implementation(project(":lib:burstcloudextractor"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:playlistutils"))
}
