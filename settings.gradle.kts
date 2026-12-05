pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx\\..*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri("third_party/webrtc/maven") } }
            filter { includeGroup("com.echo.thirdparty") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "Castora"
include(":app", ":cast-core", ":protocol-dlna", ":protocol-airplay", ":cast-media")

listOf(
    "tests/miracast-test-source",
    "apps/sender-android",
    "modules/foundation/common",
    "modules/foundation/common-android",
    "modules/media/audio-output",
    "modules/media/media-ts",
    "modules/media/playback-miracast",
    "modules/media/playback-realtime",
    "modules/media/playback-webrtc",
    "modules/protocols/miracast/miracast-wire",
    "modules/protocols/miracast/miracast-sink",
    "modules/protocols/miracast/miracast-hdcp-api",
    "modules/protocols/miracast/miracast-hdcp-software",
    "modules/protocols/miracast/protocol-miracast",
    "modules/protocols/webcast/protocol-webcast",
    "modules/protocols/webcast/webcast-api",
    "modules/protocols/xcast/protocol-xcast",
    "modules/protocols/xcast/xcast-input",
    "modules/protocols/xcast/xcast-wire",
    "modules/sender/sender-domain",
    "modules/sender/sender-media",
    "modules/sender/sender-ui",
    "modules/session/cast-api",
    "modules/session/cast-ui-api",
    "modules/ui/ui-assets",
).forEach { path ->
    val module = ":" + path.substringAfterLast('/')
    include(module)
    project(module).projectDir = file(path)
}
