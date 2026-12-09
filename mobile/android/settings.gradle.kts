pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // MSAL (login OneDrive) dipende da com.microsoft.device.display:display-mask, che non sta
        // né su Maven Central né su Google: solo sul feed pubblico Microsoft qui sotto. Il filtro
        // limita il feed a quel gruppo, così nessun'altra dipendenza può essere risolta da lì.
        maven {
            url = uri("https://pkgs.dev.azure.com/MicrosoftDeviceSDK/DuoSDK-Public/_packaging/Duo-SDK-Feed/maven/v1")
            content { includeGroup("com.microsoft.device.display") }
        }
    }
}

rootProject.name = "luca_wallet"
include(":app")
