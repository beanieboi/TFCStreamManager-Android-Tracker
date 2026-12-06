# TODO: counter detection reliability

State on 2026-12-06. Both phones run the release build from `9d436db` (APK sha256 `5fc64286…`)
and read correctly: tracker1 (`.4.80`, away) goals 3, sets 3, timeouts 0; tracker2 (`.4.228`, home)
goals 4, sets 0, timeouts 0.
Code since then (`65b562e`..`5a6884d`, not yet confirmed on the phones): per-bar reader, zoom kept on
recalibration, targeted guided recording. Deploy that build before judging the phones.

## What happened today

tracker2 read nothing ("6/8/9/10 dots in the row"). On its frame the reader found all 5 set dots
but only 4 of 7 goal dots, plus a stray blob between the bars. The black dots were found as
round blobs but failed the green ring check, and the two glare-greyed dots got no face luma.

Cause: `isFace` wanted U and V both ≤ −10. The green faces measured luma 155–195 (thresholds were
measured at 105–135), V −47 to −60, but U only +1 to −16: yellowish green, likely daylight or white
balance. Fix (`9d436db`): V ≤ −10 and U ≤ +5 (`MAX_FACE_U`). Unit tests pass; reference photos
unchanged (9 of 13 read, none wrong).

## Test frames

`testdata/stills 2026-12-06/`: analysis frames (640x480, as the reader sees them) with the score
in the name. The names start with the phone, so `ReferencePhoto.parse` skips them; no test uses
them yet.

- `tracker2 a`: 10 dots before the fix (stray blob at x 312), now all 12, sets fail
  ("sets: 2 free stretches").
- `tracker2 b`: 8 dots before the fix, now reads 4/0/0.
- `tracker2 1–5`, `tracker1 1–5`: taken right after deploying, both read correctly.

## Next

1. **Row search per block: done 2026-12-06.** `DotReader.read` reads each bar on its
   own; see docs/counter-reader.md "Dot reader" for the rules and `DotSimulationTest` for numbers.
   Measured on the recordings: inside a bar gaps reach 5.2 pitches (sets 3, timeouts 0), so the
   split is at 6.8, not 4.5 as planned. Touching stones are 0.87 to 1.01 apart, so `CAP_GAP` 0.9
   can't tell caps from stones by distance; close pairs are read both ways instead. Tried and
   dropped: a minimum dot size (0.75 of the bar's median) cut wrong reads in the simulation but
   left 12 of 13 reference photos (worn, smaller dots) unread. Left over (needs #6): in 16-15-23 a
   small glare blob left of the goal bar stands in for a missed outer goal dot (goals one low); a
   stray exactly one pitch beside a bar whose own outer dot was missed.
1b. **Zoom and focus kept: done 2026-12-06.** Zoom and lens were already saved; now the
   automatic recalibration (counters lost for 3 frames) also keeps the zoom and only looks for
   rotation and exposure (`Calibrator(keepZoom = true)`). Full calibration only on first start or by
   hand. `DotSimulationTest` scales the frames: ×0.7 to ×1.07 read as recorded, 0 wrong on clean
   frames; from ×1.15 the goal bar hits the frame edge (unread, not wrong).
1c. **Targeted guided recording: done 2026-12-06** (`Collector.plan`, 26 positions instead of 96).
   The bars read on their own, so only per-bar states matter. Weak states as recorded (unread
   share, never wrong): goals 0 24 %, 1 27 %, 6 22 %, 5 15 %; set bar 0/0 and 0/2 26-27 %, 1/1, 3/0,
   3/1, 2/2 14-20 %, 0/1 only 9 frames. Those come in all three styles, the rest once.
   **Next:** copy the new sessions into `recordings/` (evening 2026-12-06, both phones), run
   `SIM=1 nix develop -c ./gradlew :app:testDebugUnitTest --tests '*DotSimulationTest*' --rerun` and
   compare the per-bar-state table at the end of `app/build/reports/dot-simulation.txt` with the
   numbers above; any WRONG line is the priority. Then rerun the plan targets if they changed.
2. **Turn the stills into a test** that reads every frame in `testdata/stills */` and checks the
   score in the name (never wrong; count how many are read).
3. **Learn the face colour at calibration** instead of fixed U/V limits: sample the green around
   found black dots and keep per-phone limits.
4. **Exposure and white balance.** tracker2 aims at target luma 252, the faces come out much
   brighter than measured. Lock AWB and aim darker so colours hold from daylight to lamp light.
5. **Temporal smoothing.** Accept a new score only after a few agreeing frames; hold the last
   good value through short dropouts (a hand, glare).
6. **Geometry from calibration.** Store bar gap and pitch per phone; reject strays by position
   instead of by count.
7. Minor: `syncStatus` keeps "no server" from an old failure until the next send succeeds;
   `versionCode` is always 1, so phones can only be compared by APK hash.

## Debugging notes

- Frame as analysed: `curl http://<phone>:8081/frame.jpg`; `/photo.jpg` is the unzoomed,
  unrotated still and not what the reader sees. `/state` has the reading and camera settings.
- Run the reader on a JPEG: a throwaway JVM test calling `DotReader().dots(frame)`, `row(dots)`
  and `read(frame)` with `TestFrames.frame(ImageIO.read(file))` for 640x480 frames, run with
  `nix develop -c ./gradlew :app:testDebugUnitTest --tests '*Name*' --rerun -i`
  (mise's Java 26 in `.tool-versions` doesn't install; use the flake's JDK 21; `--rerun`, or
  Gradle skips the test when only env vars change).
- Install: `nix develop -c ./gradlew :app:assembleRelease`, then
  `adb -s <ip>:5555 install -r -g app/build/outputs/apk/release/app-release.apk`.
