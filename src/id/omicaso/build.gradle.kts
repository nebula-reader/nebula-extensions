import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Omicaso"
    versionCode = 8
    contentWarning = ContentWarning.MIXED

    source {
        lang = "id"
        baseUrl = "https://omicaso.fun"
    }
}
