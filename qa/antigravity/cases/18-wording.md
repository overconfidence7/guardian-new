# 18 · Wording

Two sets of rules.

**The spec's** (`docs/SPEC.md` bar 9): the parent is never told "scam", "fraud", "danger" or "alert". Copy says things like "Let's pause", "Did someone on the phone ask you to do this?", "It's OK to hang up." Helper wording (`firebase/functions/src/copy.ts`) follows the same rule because the parent can read it on the transparency screen. Never "monitor", "track" or "see what Mom is doing" (`docs/POLICY.md` §1 rule 5).

**Nate's:** every line should sound like a person wrote it, not an AI. Plain, warm, specific, short. No corporate filler ("seamlessly", "empower", "ensure", "leverage"), no stacked adjectives, no exclamation marks to sound friendly, no em-dashes, no "Please note that", no explaining what a button does when its label already says it.

### GM-COPY-001 · Banned words in parent-facing text  `P1`
**Steps:** `git grep -n -i -E "scam|fraud|danger|alert" -- android/app/src/main`. For each hit, decide whether a parent can see it (string literals in UI code, notification text, `res/values/strings.xml`) or not (comments, identifiers, log tags).
**Expect:** zero parent-visible hits. Suspect S-08 names two. List every one with file:line and a suggested replacement in Nate's voice.

### GM-COPY-002 · Helper-facing wording  `P2`
**Steps:** read every line in `firebase/functions/src/copy.ts` and the dashboard's event text (`web/src/lib/eventText.ts`), and every alert you saw in Track B.
**Expect:** calm and specific, the parent's name used naturally, no banned words, nothing the event doesn't carry (no numbers, no content). List anything that would scare or confuse a helper reading it on a lock screen at 2 a.m.

### GM-COPY-003 · Screen-by-screen read-through  `P1`
**Steps:** read every screenshot from the run aloud. For each screen, give it a score (fine / could be better / rewrite) and, for anything not fine, a rewrite.
**Expect:** a table in the report: screen, current text, problem, suggested text. Things to look for: jargon ("overlay", "role", "optimization", "default", "restricted"), instructions that don't match what Android actually shows (GM-CONS-003), the same idea worded two ways in two places (for example "pause card" vs "Hold on a minute"), messages that blame the parent, anything that sounds like a robot or a lawyer.
**In the cloud:** `CopyReadThroughTest.gm_copy_003_screenByScreenReadThrough` (JVM) draws every parent screen (each setup page and message, each consent page off and on, home, all apps, photos, reminders, every card, lock settings at each level, unlock, the transparency screen) and reads its words off the screen. Each screen is scored: "rewrite" for jargon (overlay, role, optimization, default, restricted, permission...), em dashes, exclamation marks, corporate filler, blaming the parent, lawyer words or a leaked placeholder, which fails the test; "could be better" for a sentence over 30 words; "fine" otherwise. Words in quotation marks are Android's own labels and don't count. The table (screen, score, current text, problem) goes into the daily report; suggested rewrites in Nate's voice are the daily review's job, since they need judgment. Whether the instructions match Android's screens is GM-CONS-003 to 006.

### GM-COPY-004 · The spec's example copy vs the app  `P2`
The spec's pause card says "Let's pause for a moment." / "Call Sarah first" / "I'm fine, continue"; the app says "Hold on a minute." The remote-control warning wording also differs. Note the differences and which reads better; don't treat the difference itself as a bug.
**In the cloud:** `SpecCopyTest.gm_copy_004_...` (JVM) reads F4's pause card and F5's remote-control warning out of `docs/SPEC.md`, renders the app's cards, and prints both side by side in the test log. The buttons the spec names are the app's word for word ("Call Sarah first", "I'm fine, continue", "Call Sarah"), and the app says the same things in its own words. The lines worded differently today: the headline ("Let's pause for a moment." vs "Hold on a minute."), the question ("...to do this?" vs "...to open Chase?", which names the app), the reassurance (the spec lists money, gift cards and crypto at once; the app adds tech companies and names only what that app does, and during a call starts with "It's OK to hang up."), the remote-control warning (the spec's one sentence vs the app's two, which name Microsoft, Apple, Amazon and the bank and say it's OK to hang up), "Remove this app" vs "Remove AnyDesk" and "I trust this" vs "I trust this app". The app's versions read better: they are shorter where it counts, name the app, and don't tell the parent to call someone mid-call. The test fails when either side changes, so these notes get looked at again.

### GM-COPY-005 · Docs that are out of date  `P2`
**Steps:** follow `docs/TESTING.md` "Install on a real phone" exactly as written, on the Play image and the real phone.
**Expect:** note every step that doesn't match reality (app label, menu names, where "Allow restricted settings" lives on that Android version, the "Make this phone simpler" / "Set up on my own for now" labels).
**In the cloud:** `TestingDocTest.gm_copy_005_installStepsQuoteTheLabelsTheAppShows` (JVM) reads `docs/TESTING.md` "Install on a real phone" and checks every label it quotes is still shown: Guardian's own ("Make this phone simpler", "Set up on my own for now", "Locked") in the app's source, "Test build" in the release title `test-apk.yml` sets, and the app name and APK file name. Android's own labels ("Allow restricted settings", "Power off") are listed in the test; where they live on each Android version, and following the steps on a real phone, still needs a person.
