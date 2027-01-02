import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Rosyscans"
    theme = "mangathemesia"
    versionCode = 1
    contentWarning = ContentWarning.MIXED

    source {
        baseUrl = "https://s1.rosyscans.online"
        lang = "id"
    }
}
