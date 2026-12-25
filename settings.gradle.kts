pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        maven {
            url = uri("https://jitpack.io")
            content {
                includeGroupByRegex("com\\.github\\..*")
            }
        }
    }
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
}

rootProject.name = "AutoAccounting"
include(":app", ":server", ":client")
include(":ocr")
include(":ai")
// ai 为 Git 子模块（android-kotlin-ui/ai），在线/本地 LLM provider 注册表，构建脚本由宿主提供
project(":ai").projectDir = file("ai/lib")
project(":ai").buildFileName = "../../gradle/submodules/ai.gradle.kts"
include(":ai-demo")
// ai demo app（ai/app），与 theme-demo 同理接入宿主 Run 配置
project(":ai-demo").projectDir = file("ai/app")
project(":ai-demo").buildFileName = "../../gradle/submodules/ai-demo.gradle.kts"
include(":test")
include(":theme")
// theme 为 Git 子模块（android-kotlin-ui/theme），库代码在 theme/lib，构建脚本由宿主提供
project(":theme").projectDir = file("theme/lib")
project(":theme").buildFileName = "../../gradle/submodules/theme.gradle.kts"
include(":theme-demo")
// theme demo app（theme/app），构建脚本由宿主提供，便于在宿主 Run 配置里直接运行
project(":theme-demo").projectDir = file("theme/app")
project(":theme-demo").buildFileName = "../../gradle/submodules/theme-demo.gradle.kts"
include(":tap")
