import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "SobatManga"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://sobatmanga.com"
    }

    deeplink {
        path("/manga/..*")
        path("/baca/..*")
    }
}
