import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "BacaManga"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://bacamanga.io"
    }

    deeplink {
        path("/komik/..*")
    }
}
