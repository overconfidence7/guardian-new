# 16 · Robustness

Budget phones kill apps, lose signal, run out of storage, and get their settings changed by grandchildren. Guardian has to keep working, and when it can't, say so.

### GM-ROB-001 · Process death everywhere  `P1`
**Steps:** on each screen in turn (setup pages, lock settings, a card, Help preview, the share page), press Home, `adb shell am kill app.guardianmode.debug`, return via Recents or by repeating the action.
**Expect:** no crash; a sensible screen; no half-saved state (for example, a lock level saved without a code). Record anything lost.
**In the cloud:** the host check `gm_rob_001_processDeathOnEveryScreen` (API 29, 36) kills Guardian's process with `kill -9` as root (`am kill` only takes cached processes, and Guardian runs a foreground service) after leaving each screen: setup page 2 and setup's lock code page (after picking Locked) from a plain install, left with Home; then, after setup, lock settings (after picking Guided), a pause card after an unknown call, the Help preview and the share page, left for Notes since Guardian is Home. The parent comes back by repeating the action (none of these screens is in Recents): opening Guardian, Home, Chase, the Help button, sharing again. Each must come back without a crash (crash log), on a sensible screen (the same setup page; setup's lock code or lock level page; the home screen; the card or Chase; Help's preview with its picture, or Help's first page; "Added to your photo card"), with nothing half saved: setup not done and no code from nowhere, the picked level still picked, two shared pictures each with its file. What each came back to goes to the measurements.

### GM-ROB-002 · Don't keep activities  `P2`
**Steps:** Developer options > "Don't keep activities" on. Repeat setup and a pause card flow.
**Expect:** works. Note any screen that loses what was typed or chosen.
**In the cloud:** `RecreateTest.gm_rob_002_...` (JVM) opens the real home screen, goes to "What my family can see" and to the family photos, and rebuilds the screen as Android does after taking it away. The page used to fall back to the home screen (the page was never saved), so a parent coming back from Settings lost their place; now pages that need no code come back as they were, and pages behind the code start again from home. Setup's pages coming back after a rebuild are `FirstRunTest`'s recreate tests, and the pause card's is `ThemeSwitchTest.gm_rob_008_...`.

### GM-ROB-003 · Corrupt saved state  `P1`
**Steps:** force-stop, write `{"config": 5}` into `guardian_state.json`, relaunch. Then an empty file. Then valid JSON with an unknown field and a future `schemaVersion: 2`.
**Expect:** no crash loop. Corrupt → starts fresh (by design it replaces the file). Unknown fields → ignored, everything else kept. Record what the parent sees; a silent reset of the lock and consent is worth a line in the report.

### GM-ROB-004 · Storage full  `P2`
**Steps:** fill the emulator's storage (`adb shell dd if=/dev/zero of=/sdcard/fill bs=1m count=<n>`) until a few MB are left, then add photos, trigger events, change settings.
**Expect:** no crash; record what fails and what the parent sees. Clean up afterwards.
**In the cloud:** `device_checks.py` `gm_rob_004_storageFull` (API 29 and 36) fills `/data` with one file until about 8 MB are left, then shares a picture to the photo card, takes an unknown call and opens Chase (the pause card and its event), and taps "Pause everything for 1 hour" on "What my family can see". Guardian must not crash and its process and service must still be running; what each step did (added or not, pictures and events saved before and after, the pause shown and saved) goes to the measurements. The filler file is removed whatever happens. Its first run (2026-12-17, API 29) found Guardian crashing on every state write with the disk full (DataStore's IOException); `LocalStore.update` now drops the write and keeps the state it had, which `StorageFullTest.gm_rob_004_fullStorageDropsTheWriteInsteadOfCrashing` proves on the JVM. The 12-18 run found "Pause everything for 1 hour" then silently did nothing: now a pause or turn-back-on that couldn't be saved says so under the button ("Guardian couldn't pause. This phone is out of space..."), and the host check fails unless a saved pause shows "Paused until" or an unsaved one shows that message (`StorageFullTest.gm_rob_004_pauseThatCouldntBeSavedSaysSo`, `TransparencyScreenTest.gm_rob_004_unsavedPauseIsSaidUnderTheButton`). UI dumps are deleted before each dump and fall back to the terminal, so a dump that couldn't be written isn't read as the old screen.

### GM-ROB-005 · Airplane mode and flaky network  `P1`
**Expect:** in solo mode, nothing changes. In Track B: everything on the phone keeps working offline (cards, lock, screening), events queue (`outbox`) and send later (GM-FAM-041), no error dialogs.
**In the cloud:** two halves, since the instrumented tests reach the emulator console (their calls) through the phone's own network. `RobustnessDeviceTest.gm_rob_005_offlinePairedPhoneKeepsProtectingAndQueuesEvents` (API 29, 33, 36): a phone linked to a family with its cloud link started takes an unknown call, then Wi-Fi and mobile data go off. The pause card still covers Chase (with "Call Sarah first"), the Locked level covers Settings, the pause card and "I'm fine, continue" wait in the outbox, no Android error dialog shows and Guardian's process is the same one. The host check `gm_rob_005_offlineUnknownCallSilencedAndPauseCard` (API 29, 36) places the call from the host with the linked phone already offline: no ringtone while it rings, the pause card for Chase after it, the card in the outbox, no error dialog or crash. Airplane mode itself would also stop the emulator's calls, so both use Wi-Fi and data off. Sending the queue later is GM-FAM-041 in `family.test.ts`; solo mode never starts the cloud link (`CloudStartupTest.gm_perf_007_...`).

### GM-ROB-006 · Time zone and clock changes  `P1`
**Steps:** change the time zone across midnight, change to a zone with a half-hour offset (Asia/Kolkata), turn automatic time off and set the date a year ahead, then back.
**Expect:** the home clock and greeting follow. Reminders and the check-in follow the rules in GM-HELP-027. Lock waits and unlock windows don't get stuck (GM-LOCK-055). Pause end time is shown in the new zone.

### GM-ROB-007 · Locale and right-to-left  `P2`
**Steps:** switch the system language to Spanish, then Arabic (right-to-left).
**Expect:** the app is English-only today, so English text is fine; but layouts mirror cleanly in RTL with nothing overlapping, dates and times use the locale's format where Guardian formats them, and nothing crashes. Note any hard-coded US formats.

### GM-ROB-008 · Dark mode and theme switch while open  `P2`
**Expect:** switching the system theme while a card is up redraws it correctly; Guardian's own LIGHT/DARK/SYSTEM setting (family state) wins over the system where set.
**In the cloud:** `ThemeSwitchTest.gm_rob_008_...` (JVM) opens the real card screen with a pause card up, switches the system to dark and back, and recreates the screen as Android does. Each time the same card comes back ("Hold on a minute.", "I'm fine, continue"), and its background is read off the screen: with Guardian's SYSTEM setting it follows the system, with LIGHT or DARK it stays as set whatever the system does.

### GM-ROB-009 · Multiple users and work profile  `P2`
**Steps:** create a second user on the emulator (`adb shell pm create-user test`), switch to it.
**Expect:** Guardian in the main user isn't affected; record what happens in the second user (it's not installed there). Note whether a scammer could use a guest user to get around the lock at Locked (switching users from Quick Settings): that's worth testing at Locked and reporting.

### GM-ROB-010 · Another app takes the home role  `P1`
**Steps:** install a third-party launcher (on the Play image) and pick it as home.
**Expect:** Guardian notices (home chip "Check me" when opened, Track B status "Needs attention"). At Locked, can the parent switch home apps without the code? (Settings is covered, but the launcher's own "set as default" prompt may not be; try it.)

### GM-ROB-011 · Uninstall and reinstall  `P1` `[AVD]`
**Expect:** after uninstall + reinstall, setup starts fresh; nothing from before survives (no backup). On the real phone, don't do this without Nate.
**In the cloud:** `device_checks.py` `gm_rob_011_reinstallStartsFresh` (API 29 and 36): after setup (and a picture file in `files/photos`), `pm uninstall` and a plain install leave no saved state or files; opening Guardian starts setup again with protection off and the home role gone.

### GM-ROB-012 · Upgrade from the previous testing build  `P0` `[PHONE]`
**Steps:** the phone already has an older testing build in solo mode with Nate's settings. With Nate's OK, install the current `guardian-mode-test.apk` over it (`adb install -r`).
**Expect:** installs over (same test key), keeps setup, lock level, code, photos and consent. The service restarts by itself. Record the version before and after.
**In the cloud:** `device_checks.py` `gm_rob_012_upgradeFromTheTestingBuild` (API 29 and 36) downloads `guardian-mode-test.apk` from the "testing" release, sets it up in solo mode with the parent's settings (Guided, a lock code, a photo on the home screen, every consent page answered), then installs this build over it with `adb install -r`. The device job signs with the same test key (`android/testing`) and a higher versionCode, so this is a real update. Setup, consent, the lock level and every other setting, the code's hash and salt, the photo and its file, and the home role are all kept, the service comes back by itself, and the photo card still shows the picture. Both versions go to the report's measurements.

### GM-ROB-013 · Rapid taps  `P2`
**Steps:** double- and triple-tap every button that starts something: "Turn on", "Continue", "Call Sarah first", "Send", "Save this code", "Unlock".
**Expect:** no duplicate calls, no two cards, no double events, no stuck spinners.

### GM-ROB-014 · Rotation and folding  `P2`
**Steps:** on a foldable or tablet emulator profile (Pixel Fold, a 10" tablet), go through setup and home.
**Expect:** portrait lock works or the layout still fits; nothing unusable. Record.
**In the cloud:** `AccessibilityTest.gm_rob_014_...` (JVM) lays out every parent-facing screen (setup, every consent page, home, the family page, lock settings, every card) on a 10" tablet in landscape (1280 x 800 dp) and portrait, and on an open Pixel Fold (841 x 701 dp). The manifest asks for portrait, but Android 16 ignores that on screens 600 dp wide and up for apps that target it, so the layout itself has to fit: no text cut off, nothing past the sides, no touch target under 48 dp.

### GM-ROB-015 · Dialer and messages apps missing or replaced  `P2`
**Steps:** disable the stock Messages app (`pm disable-user`), make a third-party SMS app the default, then none.
**Expect:** the Messages tile opens the default SMS app or falls back; never a crash or a dead tap without explanation.
**In the cloud:** `MessagesTileTest.gm_rob_015_...` (JVM) taps Messages on the real home screen with only the apps each test registers: a messaging app opens; with none, a texting app that only takes a new text (stock Messages disabled, another default) opens through `smsto:`; with no texting app at all the button used to do nothing, and now says "There's no app on this phone to open Messages." (the same for any home button with nothing to open).
