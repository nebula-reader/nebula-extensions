import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Noveluna"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://noveluna.arthacodestudio.com/id"
    }

    deeplink {
        path("/id/series/..*")
    }
}
