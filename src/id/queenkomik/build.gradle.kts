import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "QueenKomik"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://queenkomik.com"
    }

    deeplink {
        // Detail /series/<slug>/ dan chapter /series/<slug>/chapter/<nomor>/
        path("/series/..*")
    }
}
