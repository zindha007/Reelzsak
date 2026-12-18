# ReelZ AI (v1.0.0)

Mobile-first AI video, image, and storyboard studio for Android powered directly by the [Agnes AI API](https://wiki.agnes-ai.com/en/docs/quickstart), inspired by [lcy362/agnes-video-generator](https://github.com/lcy362/agnes-video-generator) (MIT License).

## Build APK with GitHub Actions

1. Upload and extract this repository into a GitHub repo (`main` or `master` branch).
2. Open the **Actions** tab and wait for **Build ReelZ AI APK** to finish.
3. Download the **ReelZ-AI-APK** artifact (`app-debug.apk`) and install it on Android 7.0+ (`minSdk 24`).

`settings.gradle` places Google's Maven Central mirror (`https://maven-central.storage-download.googleapis.com/maven2/`) ahead of `mavenCentral()` to reduce GitHub Actions HTTP 429 rate-limit failures.

## Setup

- Get a free API key at [platform.agnes-ai.com](https://platform.agnes-ai.com/) and paste it in **Settings → API Keys** (supports multiple keys with automatic 429 rotation).
- Or toggle **Demo preview** in Settings to test the studio layout and workflows with clearly labeled simulated previews.
- AI generation requires an active internet connection and API key.
- Agnes Video 2.5 requires public `https://` URLs for keyframe and reference media; use the **Image** tab to generate or edit a photo into a ready URL first.
- For in-browser video stitching or full Python/FFmpeg automation (TTS narration and burned-in subtitles), see [video.lichuanyang.top/studio](https://video.lichuanyang.top/studio) and [lcy362/agnes-video-generator](https://github.com/lcy362/agnes-video-generator).

## Credits

- **Built By:** Z I N D H A
- **Used Model:** Gemini Neon Ai
- **How to Build:** GitHub Workflow
