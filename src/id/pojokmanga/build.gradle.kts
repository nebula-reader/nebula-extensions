import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Pojokmanga"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://pojokmanga.io"
    }

    deeplink {
        path("/komik/..*")
        path("/baca/..*")
    }
}
