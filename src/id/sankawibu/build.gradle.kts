import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "SankaWibu"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://sankawibu.ikzir.my.id/komik"
    }

    deeplink {
        path("/komik/..*")
    }
}
