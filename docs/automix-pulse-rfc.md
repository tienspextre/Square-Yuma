# AutoMix "Pulse" engine

Blends one song into the next the way Apple Music AutoMix does. *Settings → Automix engine →
Legacy* keeps the older pair planner.

The first version followed [automix-engine](https://github.com/VertexSelection/automix-engine): a
32-beat lock where only the outgoing song changed tempo, for the last 3 s. Heard next to Apple's
AutoMix on the same songs it was clearly the rougher of the two, so on 2026-12-31 the plan and the
sound were rebuilt on Apple's. The analyzer, the models and the stretcher are the same.

What Apple does comes from two places: the recipes measured by the
[ensemble](https://github.com/videogorl/ensemble) project (MIT), and the plans an iPad logged for our
test playlist, which the planner was checked against.

## 1. Goals and constraints

- The same places, lengths, tempo glide and filter sweeps as Apple's plain styles, on our own analysis.
- No stem separation, no offline render, no full-file decode. Analysis touches 65 s at each end
  of a track (60 s window + 5 s preroll), local or streamed, and is cached for good.
- No `playbackParameters` changes while mixing: each one flushes Media3's processor chain, which
  was the stutter at the end of the old mix. Tempo lives inside the stretcher.
- Battery: one track analysed at a time; the ONNX pass is skipped under Battery Saver or
  thermal status ≥ MODERATE.

## 2. The plan (`pulse/PulsePlanner.kt`)

1. **The beat of either end** (`grid`). A straight line through the downbeats the model heard (the
   analyzer's when it was skipped), fitted to the most of them that agree, so a few read wrong move
   nothing. Tempos are read in 88–176 BPM, where a bar is a bar. Fewer than half on the line, or
   drums that do not follow it: no steady beat, no blend (ballads, live recordings).
2. **The style**, by how far apart the tempos are (`|ln ratio|`, half and double time counted as the same):

   | Gap | Style | Old song's beats | Apple's |
   |---|---|---|---|
   | ≤ 0.16 | `FILTER` | 32 | 8 |
   | ≤ 0.287 | `LONG_FILTER` (`ECHO` when there is no room) | 64 | 12 |
   | ≤ 0.30 | `ECHO` | 16 | 16 |
   | more | none: play-out | | |

3. **The old song's part** ends on its last bar line with sound still before it (`lastBar`, −32 dB).
4. **The new song's part** ends on its cue (`cueBar`): the bar its drums and bass come in on. With a
   cue less than a blend into the song it starts at the opening instead, and on the cue itself when
   there is hardly any run-up to it.

Both parts are whole bars, so the beats meet from the first to the last. Keys, singing and
loudness are not looked at: neither does Apple for these styles, and the sweep leaves the two songs
little of the spectrum to clash in.

**Tempo** (`PulsePlan`): with R = old part / new part, the old song glides from its own speed to R×
and the new one from 1/R× to its own, evenly over the blend, which lasts T = old part / ((1 + R) / 2).

**Sound** (`pulse/MixAutomation.kt`), p running 0–1 over the blend, cutoffs linear in Hz, `out n` = 1 − (1 − p)ⁿ:

| Style | Old song | New song |
|---|---|---|
| `FILTER` | low-pass 20 kHz → 200 Hz `out 2`; cut over the last 0.3 s | in over 0.3 s; high-pass 20 kHz → 0 `out 2`; low-pass 1.2 → 20 kHz p⁴ |
| `LONG_FILTER` | the same over the middle half | the same over the middle half |
| `ECHO` | low-pass → 3.5 kHz over 0.125–0.25, then cut into its own echo (one beat, 60 % feedback), gone by 0.5 | in over 0.1875–0.375; high-pass 5.2 kHz → 0 over 0.1875–0.4375 |

A report of every plan, with the reason when there is none, goes to `filesDir/automix/reports/`
(the last 50, included in *Save a report*).

## 3. Analyzer JSON additions (per window; times relative to the window start)

```json
{
  "pulseInterval": 0.5,          "pulseConfidence": 0.8,   "pulseSubdivision": 2,
  "beats":      [0.12, 0.62, ...],
  "drumOnsets": [0.11, 0.37, ...],
  "rmsDb":      {"t0": 0.0, "hop": 0.05, "v": [-23.1, ...]},
  "rhythmDb":   {"t0": 0.0, "hop": 0.05, "v": [-30.2, ...]},
  "vocalDb":    {"t0": 0.0, "hop": 0.05, "v": [-41.0, ...]}
}
```

dB values are 10·log10(mean square + 1e-10) on the analyzer's normalised mono signal. The fake
mid/high curves are removed. Existing fields are unchanged. The tail window's times are shifted
by `tailOffset` when parsed, as before.

The planner reads `drumOnsets`, `rmsDb`, `rhythmDb` and, from the older fields, the downbeats and cues.

## 4. Data structures (`pulse/PulseTypes.kt`)

- `Envelope`: segments of (t0, hop, values); `at(t)` is NaN where uncovered.
- `PulseFeatures`: `drumOnsets`, `rmsDb`, `rhythmDb`, joined across head and tail.
- `BeatGrid`: a bar line and a beat length.
- `TempoMap`: track ms → ms into the blend, monotonic; rate 1 outside it.
- `PulsePlan`: style, start and end of both parts, `ratio`, `lengthMs`, `outTempo`, `inTempo`, `pairId`.

`AutomixPlan` stays as it is for the legacy engine and the play-out.

## 5. Real-time DSP

Per deck, Media3 chain: `DjFilter → Vocal(karaoke) → Bungee → EQ`.

- **Bungee** carries a `TempoMap` keyed on the deck's source frame (position from
  `onFlush.positionOffsetUs`). Each block runs at `rate(sourceFrame) × userSpeed`. The chain's
  `getMediaDuration` integrates actual frames in/out, so the deck clock, seek bar and lyrics stay
  true. Returning to 1.0 still flushes the stretcher's held latency from history. Coming on
  mid-song, it is primed with the audio just played and starts where that left off (a fresh one
  opens with 0.22 s of silence); with a map set, 0.15 s is read ahead a little per packet first,
  so the sink never waits for it. The engine therefore
  sets the map well before the blend.
- **DjFilter** has a `mix`: a function from the song's own position to a `DeckMix` (gain, high-pass,
  low-pass, echo), read every 512 frames as the audio is worked on. It runs ahead of the stretcher, so
  its frame count is the track position. Nothing about the sound depends on the engine's own timing,
  and a half-second sink buffer does not shift it.

## 6. Engine state machine (YumaDualDeckPlayer, Pulse branch)

```
IDLE ─(both analysed, plan ready, 8 s to go)→ ARMED
ARMED: standby deck prepared at the new song's part with its mix and tempo map; the active deck gets
      its own. Up to the blend's first beat they change nothing.
ARMED ─(0.3 s before)→ BLEND: the standby is started so that its first beat is heard on the old
      song's. Both decks stay at their loudness-matched volume. Drift is measured every 500 ms and
      trimmed inside the outgoing's stretcher, never via playbackParameters.
BLEND ─(the style's pivot: 0.75, 0.625, 0.3 of it)→ HANDOFF: forwarding player attaches the
      incoming deck (UI, session, queue follow it).
TAIL: the rest of the blend, on the new song's position; then the old deck stops.
TAIL → IDLE.  Seek, skip, queue edit, sleep timer, pause beyond a stall → cancel, both decks
      reset (tail included). A new song not loaded within 0.4 s of its beat → no blend.
```

No blend (no steady beat, tempos too far apart, no room, next song not analysed yet, or seeked past it) ⇒
`PulsePlanner.playOut`, after Apple's dead-air removal: the outgoing plays to its own end, and the
incoming opens from its first sound, at full level, once that ending has dropped below −30 dB for
good (and 15 dB below the song's own level). They overlap 1–10 s; nothing is stretched or filtered.

## 7. Caching and battery

- Track analysis: `filesDir/track_analysis/<md5(trackId)>.json`, `CACHE_VERSION = 5`. A
  DSP-only result (model skipped by the guard) is stored with `modelSkipped = true` and upgraded
  later instead of re-analysed every play.
- One analysis at a time (`Semaphore(1)`), current track first, then the next one only.
- `ModelPass`: skipped under Battery Saver or thermal ≥ MODERATE; 2 inference threads, one mutex.

## 8. Testing

Pure-Kotlin unit tests (no device): beats of both songs meeting all the way through the tempo maps, the
glide, the style by tempo gap, half/double time, cue landing, downbeats read wrong, no steady beat, the
ends of every sweep, play-out placement, `TransitionRules`, the filter's `mix` (position, silence from the
first sample, no clicks, echo), tempo-map media duration math, the stretcher coming on unheard.
