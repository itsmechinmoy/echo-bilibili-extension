plugins {
    id("dev.brahmkshatriya.echo.wasm") version "1.0.0"
}

echoExtensionRepo {
    packageId = "dev.brahmkshatriya.echo.extension.bilibili"
    version = "1.0.0"
    versionCode = 1
    minEchoVersion = "0.1.0"

    author("itsmechinmoy", "https://github.com/itsmechinmoy")
    repoUrl = "https://github.com/itsmechinmoy/echo-bilibili-extension"
    license = "Apache-2.0"

    extension("bilibili") {
        name = "Bilibili"
        description = "Bilibili Music & Video Audio Extension for Echo."
        icon = "icon.png"
        tags("music", "video", "bilibili")

        permissions {
            // Covers api.bilibili.com, subtitle CDNs, cover art CDNs, and audio/video stream CDNs.
            http("*")
            credentials()
        }
    }
}
