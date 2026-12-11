# 15 · Accessibility

`docs/SPEC.md` bar 8: every touch target at least 64 dp, text starts at 130% of Android's base, WCAG AA contrast (AAA in high-contrast mode), TalkBack labels on everything, no time limits for the parent.

Screens to cover: role choice, welcome, code entry, each consent page, lock level, set code, done, home (solo and family), All my apps, Family photos, Today's reminders, What my family can see, Phone lock, unlock, each card (pause, remote-control, safe word, reminder, locked app), Help (each stage), the share result page.

### GM-A11Y-001 · Touch targets  `P1`
**Steps:** for each screen, `uiautomator dump`, then a small Python script: for every node with `clickable="true"` or `checkable="true"`, convert its bounds to dp (`adb shell wm density`; dp = px × 160 / density) and list any under 64 dp tall or wide (48 dp is Android's minimum; the spec asks for 64).
**Expect:** none under 64 dp on parent-facing screens. List each offender with screen, label and size. Text buttons ("Set up on my own for now", "Skip for now", "Go to my home screen", "I trust this app", dialog buttons) are the likely ones.

### GM-A11Y-002 · TalkBack walk-through  `P0` `[AVD]` `[PHONE]`
**Steps:** turn on TalkBack (Settings > Accessibility, or install from Play on the Play image). Do setup, call Sarah from home, handle a pause card, open the transparency screen and switch a feature off, all by swipe and double-tap only.
**Expect:** every control is reachable and announced with a clear label and role (button, switch, radio, heading). Icons that are decoration aren't announced. The pause card's headline is read first. Record every unlabeled or confusing announcement with the exact words TalkBack said. Note: Guardian must not need Accessibility itself; TalkBack is the parent's own choice.

### GM-A11Y-003 · Big text  `P0`
**Steps:** system font scale 2.0 (`settings put system font_scale 2.0`) plus display size largest, on the 720x1520 budget emulator. Also Guardian's own text size at its maximum (family state `display.fontScale` 2.0 or whatever the dashboard's top step is).
**Expect:** no text clipped or overlapping; long pages scroll; buttons grow with their text; the pause card's buttons are reachable. Screenshot every screen. Record the worst ones.

### GM-A11Y-004 · Contrast  `P1`
**Steps:** sample foreground and background colors from screenshots (light, dark, high contrast) for body text, muted text, buttons, the chip, and the pause card.
**Expect:** at least 4.5:1 for normal text and 3:1 for large text in light and dark; 7:1 in high contrast. List failures with the two hex colors and the ratio.
**In the cloud:** `AccessibilityTest.gm_a11y_004_textContrastInLightDarkAndHighContrast` (JVM, Robolectric with real rendering) draws every parent-facing screen the other accessibility tests cover (setup, consent pages, home solo and with a family, the chip, all my apps, photos, reminders, "What my family can see", phone lock, unlock and every card, including the pause card) plus initials on every avatar colour, in light, dark and high contrast, on a screen tall enough to show whole pages. For each piece of text it samples the pixels: the commonest colour in the text's box is the background and the colour that differs most from it is the text. Bars: 4.5:1 normal, 3:1 large (24 sp, or 18.66 sp bold) in light and dark, 7:1 for all text in high contrast; disabled controls are exempt. A failure names the theme, screen, text, both hex colours and the ratio. It found three, fixed in the same change: the pause and remote-control cards' boxed line was cream on light grey in dark mode (1.9:1); the chosen lock level was black on dark teal in high contrast (1.5:1); and white initials on the avatar colours missed 7:1 in high contrast (high contrast now uses deep shades) and 3:1 on coral (now a shade darker).

### GM-A11Y-005 · No time limits  `P1`
**Expect:** no screen times out on the parent: the code-entry and pause cards wait forever; the setup code countdown is on the helper's side only. The 10-minute unlock window is the only timer, and it locks quietly. The lock-code wait is shown as a clock time, not a countdown that requires reading quickly.
**In the cloud:** `NoTimeLimitsTest` (JVM): the pause card, the remote-control card and a locked app's code entry (with two digits half typed) are opened in the real `GuardianCardActivity` and left for an hour on both the main thread's and Compose's clocks: still open, same words, the digits still there. After too many tries the wait reads "You can try again at 9:41 AM." (a clock time, no seconds) and the page's words don't change while an hour passes. The 10-minute unlock window (`LockPolicy.UNLOCK_MILLIS`) is the one timer: unlocked at 9 min 59 s, locked at 10 min 1 s, with no page opened and no notification posted when it ends.

### GM-A11Y-006 · Switch Access and keyboard  `P2`
**Steps:** turn on Switch Access or attach a keyboard (`adb shell input keyevent TAB`/`DPAD`).
**Expect:** focus order is sensible top to bottom on home and cards; the focused item is visible.
**In the cloud:** `KeyboardFocusTest.gm_a11y_006_...` (JVM) moves focus as a keyboard's Tab does, in keyboard input mode, through the home screen (shield chip, then Phone, Messages, Camera, Photos, Reminders, Help, All my apps) and a pause card ("Call Sarah first", "I'm fine, continue", "Go to my home screen"), checking that order and that the focused item is on the screen each time. Switch Access itself, and a TalkBack walk-through, still need a person (GM-A11Y-002).

### GM-A11Y-007 · Color is never the only signal  `P2`
**Expect:** the shield chip says "Protected" / "Check me" / "Paused" in words, not just color; checklist items have icons and "Done" / "Not yet" labels.

### GM-A11Y-008 · Run Google's Accessibility Scanner  `P2` `[AVD]`
**Steps:** on `gm-api36-play`, install Accessibility Scanner from Play (with Nate's OK for the account), scan each screen.
**Expect:** attach the scanner's results and list anything it finds that the above missed.
