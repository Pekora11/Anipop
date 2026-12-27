import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Hentai Anipop"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "es"
        name = "Hentai Anipop"
        id = 6843653112000000701L
        baseUrl = "https://hentaila.com"
        versionId = 1
    }
}

dependencies {
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:youruploadextractor"))
}
