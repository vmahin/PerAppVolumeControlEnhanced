# Changelog

All notable changes to PerApp Volume Control Enhanced will be documented in this file.

## v0.1.3 - ANR fixes + Root Key Detection

### Added
- Root volume-key detection with no accessibility service — RootKeyDetector class uses su -c getevent to detect hardware volume keys directly on rooted devices. Falls back to accessibility mode when root unavailable. Includes device discovery, event parsing with long-press detection, process liveness monitoring with exponential backoff restart, and integration with existing overlay trigger.
- DeferredPreferenceStore pattern applied to 2 remaining direct SharedPreferences.apply() calls in NotificationActionReceiver and MainActivity, eliminating QueuedWork.waitToFinish() ANR risk.

### Changed
- MainActivity: Status line now shows key detection mode (Root keys: active/starting/unavailable/Accessibility: enabling) replacing previous Volume key listener: checking... text.
- OverlayPrefs: Added 3 new preferences — KEY_ROOT_KEY_MODE, KEY_ROOT_FALLBACK_ENABLED, KEY_ROOT_PROCESS_RUNNING — for tracking root key mode state.
- MainActivity.onResume(): Auto-starts RootKeyDetector when root key mode is enabled in prefs.
- updateOverlayStatus(): Updated mode display, warning visibility, and button states for root/accessibility modes.

### Fixed
- NotificationActionReceiver.kt:75 — Converted prefs.edit().putFloat().apply() → DeferredPreferenceStore.update { put() } to eliminate ANR risk.
- MainActivity.kt:666 — Converted .edit().putBoolean().apply() → DeferredPreferenceStore.update { put() } to eliminate ANR risk.

### Commits since v0.1.2:
- Add root key detection + ANR fixes: RootKeyDetector, OverlayPrefs updates, NotificationActionReceiver fix, MainActivity integration
- Fix volume slider reliability in the active list and overlay (Task I)
- Keep background services alive after swipe from recents (Task H)
- Fix cramped buttons and layout spacing on the main screen
- Rename project to PerApp Volume Control Enhanced and update README

---

## v0.1.2
...
