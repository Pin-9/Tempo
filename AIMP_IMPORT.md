# AIMP Android import integration

This Tempo source tree adds an AIMP import flow.

## Use in the app

1. Open **Settings → Import history → Import AIMP**.
2. Select a copy of `MusicLibrary.db` with Android's file picker.
3. Tap **Import into Tempo** and review the result.

Tempo stages the chosen file in its cache, opens the staged copy read-only, and removes the staged copy after import. The selected source database is not modified.

## Data imported

- Track title, artist, album, year, genre and duration where available.
- Dated entries from AIMP's `history` table, bounded by the track's AIMP `playcount`.
- If history has more rows than `playcount`, only the newest `playcount` rows count as plays.
- If `playcount` exceeds usable dated history, the remainder is reconstructed before the oldest known play. `date_added` is used to spread those entries when possible; their dates are approximate.
- Re-imported events are deduplicated using Tempo's existing listening-event import pipeline.

**Listening-time rule:** `estimated maximum time = Σ(track duration × AIMP playcount)`. AIMP's ~60% rule determines whether a play enters `playcount`; Tempo does **not** multiply duration by 0.6. For each counted play Tempo stores the full track runtime, intentionally giving the maximum estimate rather than measured listening time.

## Build

Open this project in Android Studio and build the `app` debug variant, or run:

```bash
./gradlew :app:assembleDebug
```

The Android Gradle build was not verified in the editing environment because the required Gradle distribution could not be downloaded there. Build and test the project in an Android Studio environment with the required SDK and Gradle dependencies installed.
