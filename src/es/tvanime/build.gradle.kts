import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "TVAnime Anipop"
    versionCode = 3
    contentWarning = ContentWarning.NSFW
    libVersion = "14"

    source {
        lang = "es"
        name = "TVAnime"
        id = 6843653111544137564L
        baseUrl = "https://tvanime.tv"
        versionId = 1
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:youruploadextractor"))
    implementation(project(":lib:pixeldrainextractor"))
}
