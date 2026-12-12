# Meowmba Mobile

Meowmba is a mobile assistant for Android and iPhone. In **Projects**, choose a lead model and assign helpers to different providers. Local inference is available when the matching runtime and model are installed. The **Desk** shows the cats taking turns as work moves between them.

## Follow a task

Open Projects, create or select a project, then choose **Edit team**. Pick a lead and helpers, select their models and save the team. Give them a small task and choose **Delegate work**. Open **Watch on Desk** to follow the handoffs. Check the project for the actual responses.

| Source | Android | iPhone |
| --- | --- | --- |
| Team setup and delegation | [Projects](android/app/src/main/java/com/meowmba/projects/) | [Projects](iphone/composeApp/src/commonMain/kotlin/com/meowmba/projects/) |
| Animation | [Desk](android/app/src/main/java/com/example/meowmba/ui/desk/) | [Project Desk](iphone/composeApp/src/commonMain/kotlin/com/meowmba/projects/ProjectDeskWindow.kt) |
| Team tests | [Android tests](android/app/src/test/java/com/meowmba/projects/ProjectTeamTest.kt) | [Shared tests](iphone/composeApp/src/commonTest/kotlin/com/meowmba/projects/ProjectTeamTest.kt) |

## Developer setup

- **Android** — Open [android](android/) in Android Studio with SDK 37 and NDK 27.0.12077973. Set the SDK path locally. Review the [build profiles](android/app/build.gradle.kts) and [asset preparation scripts](android/scripts/). From that directory use `./gradlew :app:assembleDebug` after supplying the required assets. The chat QA profile has its own native runtime requirements and carries version code 305.
- **iPhone** — Review the [native setup scripts](iphone/scripts/) and [Apple acceleration notes](iphone/iosApp/APPLE_ACCELERATION.md) for the chosen runtime. Open [Meowmba.xcodeproj](iphone/iosApp/Meowmba.xcodeproj/) in Xcode on macOS. Select your own development team, app identifiers and entitlements for the app and widgets. The project is marked 0.1.1, build 2.

This source snapshot omits signed packages, provisioning profiles, private service configuration, user data, model weights and machine-specific native builds. Supply your own authorized dependencies and provider settings. Example addresses and identities are placeholders. Keep credentials outside version control.

The team logic and panel match across the two source trees. The public export has not been rebuilt with a new developer's signing and model environment.
