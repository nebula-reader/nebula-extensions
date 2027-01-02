import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Kuzenime"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://kuzenime.web.id"
    }

    deeplink {
        path("/comic/..*")
    }
}
