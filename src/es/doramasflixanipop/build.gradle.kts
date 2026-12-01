import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Doramasflix Anipop"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "es"
        name = "Doramasflix"
        id = 2319452570504304414L
        baseUrl = "https://doramasflix.io"
        versionId = 2
    }
}

dependencies {
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vudeoextractor"))
    implementation(project(":lib:uqloadextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:streamlareextractor"))
    implementation(project(":lib:youruploadextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:mixdropextractor"))
    implementation(project(":lib:burstcloudextractor"))
    implementation(project(":lib:fastreamextractor"))
    implementation(project(":lib:upstreamextractor"))
    implementation(project(":lib:vidhideextractor"))
}
