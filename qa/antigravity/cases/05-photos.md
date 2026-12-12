# 05 · Photos

Two ways in on the phone itself (`docs/SPEC.md` F15): Android's photo picker from "Family photos" > "Add photos from this phone", and Share > "Add to photo card" from any app. Pictures are resized to 1600 px on the longest side and kept on the phone only; nothing is uploaded. Up to 30 are kept. Family photos from the dashboard are Track B (GM-FAM-030).

Put test images on the emulator first: `adb push <file> /sdcard/Pictures/` then `adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Pictures/<file>` (or open them once in the Photos/Files app). Make a set: a 4000x3000 JPEG, a portrait 3000x4000 JPEG, a PNG with transparency, a HEIC (from a real phone), a 50 MB panorama, a 1x1 GIF, a WebP, a corrupt file named `.jpg`.

### GM-PHOTO-001 · Empty state  `P2`
**Expect:** "Family photos" says "When your family sends photos, you'll find them here.", an "Add photos from this phone" button, and the hint about tapping Share in Google Photos, Amazon Photos or the gallery and picking "Add to photo card".

### GM-PHOTO-002 · Add from the picker  `P0`
**Steps:** "Add photos from this phone", pick three images.
**Expect:** no permission prompt (the system picker needs none). All three appear on "Family photos" newest first. The home screen photo card shows the newest. No `READ_MEDIA_IMAGES` permission requested at any point.
**In the cloud:** `PhotoDeviceTest.gm_photo_002_addFromThePickerWithoutAPermission` (API 29, 33, 36): "Add photos from this phone" opens Android's own picker (the photo picker, or the documents picker it falls back to; which one is logged) with no permission dialog, and backing out adds nothing. Then three pictures are handed back the way the picker returns them (picking inside Android's picker is its own UI, different on every level, so that tap is stood in for): all three are saved newest first (the last picked on top, checked by each file's colour), the page shows them, and the home photo card's pixels are the newest picture's colour. Guardian requests none of `READ_MEDIA_IMAGES`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE` or `ACCESS_MEDIA_LOCATION`, and no permission screen resumed during the test.

### GM-PHOTO-003 · Share one picture from another app  `P0` `[AVD]` `[PHONE]`
**Steps:** in Google Photos (or the Files app / gallery on the emulator), open a picture, Share, pick "Add to photo card" (record the exact label and icon in the share sheet).
**Expect:** "Adding your photos", then "Added to your photo card" and "The picture is on your home screen now.", with "Go to my home screen" and "Back to the other app". Both buttons do what they say. The home screen shows the picture. On the real phone, also try Amazon Photos if installed (ask Nate).
**In the cloud:** `PhotoDeviceTest.gm_photo_003_shareOnePictureFromAnotherApp` checks the share-sheet entry is "Add to photo card", shares a gallery picture (a MediaStore content URI with a read grant) with the Notes stand-in in front, then checks both buttons and the photo card. The emulators have no Google Photos; the entry's icon resource is logged.

### GM-PHOTO-004 · Share several  `P1`
**Steps:** select 5 pictures, Share, "Add to photo card".
**Expect:** "The 5 pictures are on your home screen now." All five show.
**In the cloud:** `PhotoDeviceTest.gm_photo_004_shareSeveral` (API 29, 33, 36): five pictures of different colours shared at once (`ACTION_SEND_MULTIPLE` with MediaStore URIs and a read grant, as a gallery sends a selection) while Notes is in front. The page says "The 5 pictures are on your home screen now.", all five are saved once each, newest first, and "Family photos" shows each one, found by its colour on screen while scrolling.

### GM-PHOTO-005 · Pictures are resized and kept privately  `P1`
**Steps:** share the 4000x3000 JPEG. `adb shell run-as app.guardianmode.debug ls -l files/photos`, pull one file (copy to /data/local/tmp first, as in RUNBOOK §7) and check its size.
**Expect:** saved as JPEG, longest side 1600 px, a few hundred KB. Stored in app-private `files/photos/`, nowhere on shared storage. Nothing sent over the network (logcat and, in Track B, the Storage emulator show no upload).
**In the cloud:** `PhotoImportDeviceTest.gm_photo_005_resizedToJpegAt1600AndKeptPrivately` (all three levels) gives the importer the share page uses a 4000x3000 JPEG: one JPEG of 1600x1200 under 1 MB in Guardian's private `files/photos`; a 1500x4500 picture comes out 533x1600 and a 320x240 one isn't enlarged. The importer has no network code; the upload side is Track B.

### GM-PHOTO-006 · Odd files  `P1`
**Steps:** share the PNG, HEIC, WebP, GIF, the 50 MB panorama and the corrupt `.jpg`, one at a time.
**Expect:** each either works or shows "That didn't work" / "Those pictures couldn't be added. Try sharing them again." No crash, no hang over 10 s, no out-of-memory on `gm-api29-budget` with the panorama (watch logcat for `OutOfMemoryError`).
**In the cloud:** `PhotoImportDeviceTest.gm_photo_006_oddFilesWorkOrFailWithoutCrashing` (all three levels, the budget API 29 image included): a PNG, a WebP and a 9000x1500 panorama are each added as a JPEG of at most 1600 px in under 10 s; a corrupt `.jpg`, a text file named `.jpg` and a file that is gone add nothing (the share page then says "That didn't work") and leave no files; a batch with bad files keeps the good one. The emulators can't make HEIC or animated GIF files, so those stay with the phone pass.

### GM-PHOTO-007 · The 30-photo limit  `P1`
**Steps:** add 35 pictures in batches.
**Expect:** the 30 newest are kept; the oldest go, and their files are deleted from `files/photos` (count them).
**In the cloud:** `PhotoImportDeviceTest.gm_photo_007_keepsTheNewest30AndDeletesTheRest` (all three levels): 35 pictures in batches of 5 leave the 30 newest, newest first, and exactly their 30 files; one share of 35 keeps 30.

### GM-PHOTO-008 · Remove a photo  `P1`
**Expect:** each local photo has "Remove this photo". It disappears from the page and the home card, and its file is deleted. Removing the last one returns the card to its empty text.

### GM-PHOTO-009 · Photos survive restarts and app updates  `P0`
**Steps:** add photos, force-stop, reopen; reboot; install the same APK again with `adb install -r`.
**Expect:** all photos still there and showing.
**In the cloud:** `device_checks.py` `gm_photo_009_photosSurviveRestartUpdateAndReboot` (API 29 and 36) puts a one-colour picture where the importer leaves one, then after a force stop, `adb install -r` and a reboot checks the saved entry, the file, and that the photo card's pixels are the picture's colour.

### GM-PHOTO-010 · Photo source permission runs out  `P2`
**Steps:** share from Google Photos, then clear Google Photos' data or uninstall it.
**Expect:** the picture stays on Guardian's card (it was copied, not linked).
**In the cloud:** `PhotoImportDeviceTest.gm_photo_010_pictureStaysWhenTheSourceGoesAway` (API 29, 33, 36) hands Guardian a `content://` picture from the phone's shared picture store, as Google Photos and the gallery do, then deletes it there, so the address no longer opens (as when Google Photos is cleared or uninstalled). Guardian's copy is its own `file:` in `files/photos`, still the same picture at the same size, and the home screen's photo card still shows it.

### GM-PHOTO-011 · Photo card wording  `P2`
**Expect:** a photo added today reads "Today"; with a sender (family photo in Track B), "Today from Sarah". Yesterday: "Yesterday". Older: the weekday name. Note: is a weekday name confusing for a photo from 3 weeks ago? Suggest better if so.

### GM-PHOTO-012 · Share target is visible at Locked  `P2`
**Steps:** at Locked, from the Camera tile take a picture, then share it from the camera's preview.
**Expect:** the share sheet works and "Add to photo card" works. Record whether opening the camera's gallery leads to an app that's covered (Google Photos, if not on the allowed list).
**In the cloud:** `PhotoDeviceTest.gm_photo_012_shareWorksAtLocked` (on the emulators): at Locked, a picture shared from an allowed app (the Notes stand-in, since the emulator's camera can't take a real picture) reaches "Added to your photo card" with no lock page over it, one photo is saved, and "Back to the other app" goes back to it, not to a lock page. Whether the camera is on the Locked level's allowed list and whether Google Photos is covered there go to the test's log; the camera, when there is one, must be allowed.
