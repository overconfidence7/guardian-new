# 02 · Setup and consent

Run this file by hand, tapping through Android's real permission screens, on `gm-api36`, `gm-api29-budget`, `gm-api36-play` and the real phone. This is the one place where "fast setup" with adb is not allowed: the point is the parent's experience.

Path: Role → "Make this phone simpler" → "Set up on my own for now" → six consent pages → lock level → lock code → Done.

The six pages, in order (`ui/onboarding/ConsentPages.kt`):

| # | Title | Asks Android for |
|---|---|---|
| 1 | A simpler home screen | Home app role, Phone calls (CALL_PHONE) |
| 2 | Pause before sending money | Usage access, Display over other apps |
| 3 | Quiet unknown callers | Call screening role, Phone state, Contacts |
| 4 | A daily "I'm OK" | nothing |
| 5 | Reminders | Notifications, Alarms and reminders, Full-screen notifications |
| 6 | Keep Guardian awake | Ignore battery optimization |

### GM-CONS-001 · Every page says what's shared and what isn't, before any Android prompt  `P0`
**Steps:** on each page, before tapping anything, screenshot.
**Expect:** "Step N of 6" with a progress bar, the title, the intro, a box "Your family will see" and a box "Never shared". No Android permission dialog has appeared yet on any page. Text matches `ConsentPages.kt`. This is Play's prominent-disclosure requirement (`docs/POLICY.md`).

### GM-CONS-002 · "Turn on" then a checklist, one Android screen at a time  `P0`
**Steps:** page 1, "Turn on".
**Expect:** a line "Android will ask you to allow a few things.", a checklist with an empty circle next to each thing still needed ("Guardian is the home screen", "Can call family with one tap"), an "On the next screen" box with the plain instruction for the first missing item, a "Continue" button and a "Skip for now" text button. Android's own screen opens for the first missing item.

### GM-CONS-003 · Home app role  `P0`
**Steps:** on Android's home app chooser, pick Guardian Mode and confirm.
**Expect:** back in setup, "Guardian is the home screen" is ticked. The instruction shown before was "Choose Guardian Mode, then tap "Set as default"." Check that matches what Android actually shows on each API level; if Android's wording is different (it often is), report the difference and the real wording per device.
**In the cloud:** `device_checks.py` `gm_cons_003_homeRoleRequestComesBackTicked` (API 29 and 36), from a plain install that isn't the home app: page 1's Turn on opens Android's home role request (or Settings' default home app screen where there is none), the dialog must name Guardian Mode and have the instruction's "Set as default", real taps on Guardian Mode and Set as default make Guardian the home app, and setup comes back on page 1 with "Guardian is the home screen" ticked. Android's words and the taps are in the report's measurements. Turn on opens the request straight away, so the instruction only shows when the parent comes back without picking Guardian. Seen on 2026-11-25: both levels show "Set Guardian Mode as your default home app?" with Guardian Mode and Pixel Launcher to pick from, Cancel and "Set as default" (2 taps); the instruction matches. On API 36 holding the home role also allows Display over other apps (page 2 then skips that screen); on API 29 it doesn't.

### GM-CONS-004 · Phone calls permission  `P0`
**Expect:** Android's "Allow Guardian Mode to make and manage phone calls?" dialog. After Allow, the checklist ticks it, all items done, "All set" and a "Next" button.
**In the cloud:** `device_checks.py` `gm_cons_004_gm_cons_007_gm_cons_009_runtimeDialogsInSetup` (API 29 and 36), from a plain install with nothing granted but the roles and special access: page 1's Turn on shows Android's "make and manage phone calls" dialog once, a real tap on Allow grants it, and the page says "All set" with Next. What Android showed is in the report's measurements.

### GM-CONS-005 · Usage access deep link lands on Guardian's switch  `P0`
**Steps:** page 2, Turn on, Continue.
**Expect:** Settings opens on Usage access, ideally straight on Guardian's entry. Turn it on, press Back: you're back in setup with it ticked. Record per device whether it opened the list or Guardian's own switch, and how many taps it took. If Settings refuses ("restricted setting"), see GM-CONS-012.
**In the cloud:** `device_checks.py` `gm_cons_005_usageAccessOpensOnGuardiansSwitch` (API 29 and 36): page 2's Turn on must open Usage access on Guardian's own switch (its name and one switch), not the full list; a real tap on the switch allows it, Back returns to page 2 with "Can tell which app is open" ticked. Which screen opened, its words, and the taps and Back presses are in the measurements. Seen on 2026-11-25: Guardian's own switch on both levels, 1 tap and 1 Back. API 29 calls it "Usage access" / "Permit usage access", API 36 "App usage data" / "Permit access to app usage data".

### GM-CONS-006 · Display over other apps  `P0`
**Expect:** Settings opens on Guardian's "Display over other apps" switch. After turning it on and pressing Back, it's ticked.
Android 11 and later ignore the app's package for this screen and always open the full app list, so there the instruction shown before Continue must tell the parent to find Guardian Mode in the list.
**In the cloud:** `device_checks.py` `gm_cons_006_displayOverOtherAppsInstructionMatchesSettings` (API 29 and 36): Usage access first, then Guardian's instruction is read and Continue tapped. On API 29 Settings must open Guardian's own switch; on API 30+ the list, and then the instruction must say to find Guardian Mode in it. The switch the instruction names must be on Settings' switch page; real taps (Guardian Mode in the list, then the switch) and Back give "All set". On API 30+ the instruction now says to find Guardian Mode in the list and press Back twice (was known bug CONS-OVERLAY-LIST, fixed 2026-11-25). Seen on 2026-11-25: API 29 opens Guardian's own "Allow display over other apps" switch (1 tap, 1 Back); API 36 opens the full list (Guardian Mode among Google's apps), 2 taps and 2 Backs.

### GM-CONS-007 · Call screening role, phone state and contacts  `P0`
**Steps:** page 3. Grant all three, one at a time.
**Expect:** the screening role dialog says something like "Set Guardian Mode as your default caller ID & spam app?" (record the real wording). Then the phone-state and contacts dialogs. All three ticked.
**In the cloud:** the role, in `ConsentDeviceTest.gm_cons_007_screeningRoleOpensAndroidsDialogAndComesBackTicked` (API 29, 33, 36): Android's role request for `android.app.role.CALL_SCREENING` names Guardian Mode and its "Set as default" gives Guardian the role, back on page 3 ticked; the dialog's words are logged. Phone state and contacts, in `device_checks.py` `gm_cons_004_gm_cons_007_gm_cons_009_runtimeDialogsInSetup` (API 29 and 36), with real taps on Allow: Android asks for contacts with its own dialog, and grants phone state without asking because page 1's Phone calls is in the same group; both end granted and the page says "All set".

### GM-CONS-008 · Daily check-in page has no Android prompt  `P1`
**Expect:** page 4, "Turn on" goes straight to "All set" and Next. "Not now" moves on. No Android dialog either way.

### GM-CONS-009 · Reminders: notifications, alarms, full screen  `P0`
**Steps:** page 5. On API 33+ the notification dialog; on API 31+ the "Alarms & reminders" switch; on API 34+ the "Full-screen notifications" switch.
**Expect:** each opens the right screen for Guardian, and comes back ticked. On API 29, notifications and alarms are ticked already and only what's needed is asked.
**In the cloud:** `device_checks.py` `gm_cons_004_gm_cons_007_gm_cons_009_runtimeDialogsInSetup` (API 29 and 36): on API 29 Turn on goes straight to "All set" with no Android screen; on API 36 Android's notifications dialog (Allow tapped) unless notifications were already allowed by then (recorded in the measurements; on 2026-11-03 they were), then Guardian's own "Alarms & reminders" and full-screen notification pages in Settings, one at a time with Continue, each back to page 5 ticked. What Android showed is in the report's measurements.

### GM-CONS-010 · Battery page  `P1`
**Expect:** Android's "Let app always run in background?" dialog. After Allow, ticked. On the real phone (likely Samsung or Motorola), note whether the OEM has its own extra battery screen Guardian doesn't mention (Samsung "Never sleeping apps", Motorola "Battery optimization"). Report what extra steps a parent would need.
**In the cloud:** the host check `gm_cons_010_batteryPageAsksAndroidAndComesBackTicked` (API 29, 36) walks a plain install to page 6 with "Not now" on the pages before it, taps Turn on, and expects Android's own question about running in the background with an Allow button (what Android said goes to the measurements). A real tap on Allow must put Guardian on Android's battery allowlist (`dumpsys deviceidle whitelist`) and bring setup back on page 6 with "Android won't put Guardian to sleep" ticked. Emulators have no OEM battery screens, so Samsung's and Motorola's extra steps stay a real-phone check.

### GM-CONS-011 · "Not now" and "Skip for now" really skip  `P0`
**Steps:** fresh install. Page 1 "Turn on", then "Skip for now" without granting. Page 2 "Not now". Page 3 "Turn on" then grant only Phone state, then "Skip for now". Finish setup.
**Expect:** setup completes. No permission is granted that the parent didn't allow (`adb shell dumpsys package app.guardianmode.debug | Select-String granted=true`, `appops get app.guardianmode.debug`). Saved `consent` (state JSON) shows `home: true`, `pause: false`, `calls: true`. After setup, the home screen shield chip says "Check me" (something the parent agreed to is missing). Nothing nags with a dialog.

### GM-CONS-012 · Restricted settings on the Play image and real phone  `P0` `[PHONE]`
**Steps:** on `gm-api36-play` (sideloaded APK), page 2, Continue to Usage access.
**Expect:** Android may grey out the switch with "Restricted setting". Record exactly what the parent sees. Then follow `docs/TESTING.md` "Install on a real phone" step 3 (App info > ⋮ > "Allow restricted settings") and check it works. Report: does Guardian's own screen give any hint of what to do? (It doesn't today, as far as the code shows; a sideloading tester will get stuck here. Suggest wording.)

### GM-CONS-013 · Denying a runtime permission twice  `P1`
**Steps:** page 1, Turn on, deny "make and manage phone calls" twice (Android stops asking after the second deny).
**Expect:** setup doesn't loop. Continue now does something sensible (opens App info, or nothing). Record what happens and whether the parent can still finish.

### GM-CONS-014 · Back inside the consent pages  `P1`
**Steps:** on page 4, press Back three times; then go forward again.
**Expect:** pages 3, 2, 1 in order, each showing its earlier answer (an accepted page shows its checklist or "All set", not "Turn on"). Back from page 1 goes to Welcome (solo). Going forward keeps answers.

### GM-CONS-015 · Leaving setup half way and coming back  `P1`
**Steps:** on page 3, press Home (Guardian may already be the home app after page 1, so you may land back in Guardian; record what happens). Open Settings, come back.
**Expect:** setup resumes at the same page or restarts cleanly. Guardian never shows a half-working home screen before setup is done. If pressing Home while Guardian is the home app but setup isn't done traps you in setup with no way out, that's a P0 (the parent can't use their phone).
**In the cloud:** `FirstRunTest.gm_cons_015_leavingSetupHalfWayAndComingBackResumesThePage` (JVM) answers page 1 (Turn on) and page 2 (Not now), then on page 3 leaves setup and comes back (Home, Settings, back: the activity stopped and resumed) and has Android rebuild it from nothing (a new activity knows only what setup saved, as after low memory or the launcher task being rebuilt once Guardian is the home app). Each time it's page 3, "Step 3 of 6", with "Turn on"; Back shows pages 2 and 1 with their answers kept. Home pressed while Guardian is already the home app and setup isn't finished opens setup again (`MainActivity` hands straight to `OnboardingActivity`), never the home screen, and setup stays unfinished. The parent isn't trapped: Back on setup's first screen leaves it (`gm_inst_004`).

### GM-CONS-016 · Revisiting permissions after setup  `P1`
**Steps:** after setup, revoke Usage access with adb, return to the home screen.
**Expect:** shield chip "Check me". Tapping the chip opens "What my family can see". Is there any way for the parent to fix the missing permission from there? Record. (The spec says every consent screen is reachable later from the transparency screen, `docs/POLICY.md` "Prominent disclosure"; if it isn't, that's a P1 bug.)
**In the cloud:** `HomeDeviceTest.gm_cons_016_missingPermissionCanBeFixedFromWhatMyFamilyCanSee` (API 29, 33, 36) takes Usage access away with `appops`, goes Home: the chip says "Check me" and opens "What my family can see" (the page is logged). The page lists what needs to be turned back on, each with a "Turn on"; the test taps it, checks Android's Usage access page opens, then restores the permission and checks the chip says "Protected" again. (Was known bug CONS-REVISIT, fixed 2026-11-06.)

### GM-CONS-017 · Consent wording reads naturally  `P2`
Read every consent page out loud as if to a 75-year-old. Flag anything confusing, jargon ("overlay", "role", "optimization"), or anything that sounds written by a machine. Suggest better wording in the report.
