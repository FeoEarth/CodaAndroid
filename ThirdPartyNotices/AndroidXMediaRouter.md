# AndroidX MediaRouter system output switcher

Copyright 2022 The Android Open Source Project.

`PlaybackDeviceButton.kt` uses the Android 11–13 system output switcher actions and extras documented by AndroidX `SystemOutputSwitcherDialogController`, with trusted system handler checks. The app uses the public `MediaRouter2` method on newer Android versions. [AndroidX source](https://github.com/androidx/androidx/blob/androidx-main/mediarouter/mediarouter/src/main/java/androidx/mediarouter/app/SystemOutputSwitcherDialogController.java) · [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0)
