import io.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "HentaiYTExt"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "14"

    source {
        lang = "es"
        name = "HentaiYT"
        id = 6843653112000000001L
        baseUrl = "https://hentaiyt.pro"
        versionId = 1
    }
}
