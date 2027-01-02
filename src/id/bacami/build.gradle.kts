import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Bacami"
    versionCode = 5
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://v2.bacami.site"
    }

    deeplink {
        path("/..*")
    }
}
