# Prism TV fork

Upstream: [Yigder/Prism](https://github.com/Yigder/Prism), based on 1.9.1 (f464d22b5962cf17748a4556feefca74fdae970f). Licensed GPLv3, see LICENSE.

The Android TV-only modules are opt-in and kept separate from upstream:
- OLED: Home, Search, Library and Settings use an opaque black background only when enabled. Player, lyrics, video, Sing, screen mute, ambient and phone UI retain upstream rendering.
- Podcasts: TV-native screens atop Prism's existing YouTube Music/RSS/episode playback stores. Public podcast directory discovery uses Apple's public catalogue; follows and verified feed episodes go through Prism RSS. The search and discovery concepts are inspired by [GlassCast](https://github.com/theglassmaker/GlassCast-for-Android), also GPLv3. No separate playback engine or external paid service.

Module preferences are stored independently and default off. Update upstream on a separate integration branch, reapply the small integration edits in TvRoot/TvSettingsPages, resolve version code monotonically, and run the targeted TV/podcast regression tests before signing. Retain the private repository signing secret and published manifest public key; never replace the keys on an upgrade.

This fork uses manual signed release installation. The original author uses a different certificate, so the first install cannot replace the official app in place. Back up Prism settings/library as applicable before switching; ordinary subsequent fork APK updates keep the application ID, signature, data and settings. Do not uninstall automatically.

GitHub Actions stores only Gradle dependency/wrapper cache. After tests it signs the APK and publishes a commit-addressed prerelease with an Ed25519-signed manifest. Termux's existing release-get mode verifies the exact tag/commit, pinned public key, SHA-256 and file sizes before installation; Android verifies the APK's signer. The in-app checker is scoped to this fork to avoid offering differently signed upstream builds; SHA-addressed prereleases are installed manually.
