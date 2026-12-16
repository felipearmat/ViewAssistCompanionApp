# Fork extensions ("casa" protocol)

What this fork adds on top of the upstream VACA protocol, for the Home Assistant side that drives it.
All of it travels over the existing Wyoming connection as VACA custom events:

- **HA → app**: `custom-event` with `event_type: "action"` (`{"action": <name>, "payload": {...}}`) or
  `event_type: "settings"` (`{"settings": {<key>: <value>}}`).
- **App → HA**: `custom-event` with `event_type: "status"` and `data: {<kind>: {...}}`, or
  `event_type: "settings"` when a setting changed on the device.

The app advertises what it supports in `capabilities` → `casa_protocol` (currently 1) and
`casa_features` (`wyoming/WyomingCapabilitiesBuilder.kt`, `CASA_FEATURES`). HA should check a feature
before using it, so an older build is never sent something it doesn't understand.

## Calibration and measurement

### Measure mode — action `measure_mode` `{"seconds": 1-120}` (0 ends it)

The microphone is captured as raw as the device allows: `UNPROCESSED` where supported, otherwise
`VOICE_RECOGNITION` (Android requires it without gain control or noise reduction; `MIC` is avoided because
some devices' own gain control turns the microphone down after loud sounds). The platform's gain control,
noise suppressor and echo canceller are switched off on the session; WebRTC, the noise gate, `mic_gain`
and ducking are bypassed. It always ends by itself: at the end of the time, on 0, when HA disconnects or
when the satellite stops. Status `measure_mode {active, mic_source, reason}`.

While it is on, `output_level` goes every 250 ms: `playing`, `mic_dbfs`, `mic_peak_dbfs`, `mic_clip_pct`,
`mic_loudness_db` + `loudness_s` (K-weighted loudness of the raw microphone over that report),
`mic_loudness_int_db` + `loudness_int_s` (since what plays last changed), `stream_volume`, `stream_max`,
`output`, `output_key`.

### Test sounds — action `play_test`

Payload: `kind` (`click` | `chirp` | `noise` | `pink` | `sweep`), `stream` (`tts` | `music` | `alarm` |
`notification`), `level` (0-1), `seconds`, and optionally:

- `id` — returned in the result, so concurrent requests can be told apart;
- `step` — the layer's Android volume step for this test only; always restored afterwards (error,
  cancellation, measure mode ending), and the temporary change is not reported to HA;
- `apply_player_gain` (music) — the test also gets the player's current digital volume (Sendspin);
- `aec: true` (music; `noise`, `pink` or `sweep`) — the echo test below;
- `aec_delay_ms` — the reference delay the echo test uses (default: the output's), not saved.

`sweep` and `aec` need measure mode. A refused test is answered too, with `error`
(`measure_mode_off`, `aec_needs_music`, `aec_needs_noise_pink_or_sweep`, `echo_test_unavailable`,
`test in progress`, `conversation in progress`, `already playing ...`).

Result — status `test_result`: `id`, `kind`, `stream`, `level`, `out_dbfs`, `mic_rms_dbfs`,
`mic_peak_dbfs`, `mic_rms_dbfs_before` (the noise before the sound), `snr_db`, `mic_rms_net_dbfs`
(noise taken out in power), `mic_clip_pct`, `mic_loudness_db`, `loudness_s`, `mic_source`, `output`,
`output_type`, `output_key`, `stream_volume` (the step used), `stream_max`; plus:

- `click` / `chirp` / `sweep`: `latency_ms` (`chirp`/`sweep`: by correlation, with `correlation`);
- `sweep` (2 s exponential sweep, 60 Hz - 7 kHz): `ir_snr_db` and `bands_db` — the response of the
  125-4000 Hz octaves relative to the mean of 500-2000 Hz, from the impulse response;
- `aec`: `erle_db` (raw minus cancelled, second half of the sound), `aec_mic_rms_dbfs`, `presented_ms`
  (when Android presented the sound), `acoustic_ms` (when the microphone heard it), `ref_correlation`,
  `ref_delay_ms` (what is left after the delay in use; negative = reference too late) and
  `aec_delay_hint_ms`;
- `player_gain` with `apply_player_gain`; `layer_gain` when the layer is in digital mode.

Peaks under 10× the mean of the search window (`Measure.MIN_PEAK_RATIO`) count as not heard.

### Per-output calibration settings

Remembered per output (`"<type>:<product name>"`, the `output_key`): when the output changes, the app
applies what was saved for it — or the neutral value — and sends the settings back.

| Setting | Values | Effect |
|---|---|---|
| `echo_cancellation` | bool | WebRTC echo canceller (Sendspin music as reference) |
| `aec_delay_ms` | 0-1000 (0 = the canceller finds it) | holds the echo reference back |
| `voice_eq` | `"125:-3,250:0,500:0,1000:0,2000:2,4000:1"`, -12..+6 dB, `""` = none | the assistant's voice, by `DynamicsProcessing` (Android 9+) |
| `layer_volume_mode` | `step` \| `digital` | voice layer (TTS, thinking, feedback sounds) |
| `alarm_volume_mode` | `step` \| `digital` | alarm layer |

`layer_db_per_step` (0.5-10, default 3) is global. In `digital` mode the app applies the layer's own
Android step as a gain on what it plays (`-(max - step) × layer_db_per_step` dB, step 0 = silent), for
outputs where the step doesn't reach the speaker (e.g. a Bluetooth speaker in absolute volume).

Status `output` `{output_key, output, output_type, aec_delay_ms, voice_eq, layer_volume_mode,
alarm_volume_mode, layer_db_per_step}` goes with every `capabilities` answer, on each output change and
right after HA sets one of these settings.

### Other measurement

- `output_level` with the setting `volume_diagnostics` (off by default): every second while something
  plays, plus a summary at the end of each spoken reply.
- Status `ambient_noise` every ~10 s of idle.
- `duck_attack_ms` / `duck_release_ms` (0-2000): ramps of the music ducking.

## Request audio variants (transcription study)

Settings `request_audio_variants` (off by default) and `request_audio_reference` (off). With them on,
each request is kept from the wake word (or the start of a continued conversation) to the end of
speech, from the very same microphone frames, and sent once the pipeline has finished, as custom event
`request_audio` with a 16 kHz mono 16-bit WAV payload, one per variant:

- `raw` — the microphone as read;
- `aec` — only an echo canceller (a second WebRTC instance, no noise suppression, gain control or
  high-pass), with the music this device plays (Sendspin) as reference; equal to `raw` while nothing
  plays (`aec_active` false);
- `processed` — exactly what went to HA's speech-to-text;
- `reference` (with `request_audio_reference`) — the reference given to the canceller, lined up with
  the microphone frames by arrival, silence where nothing played.

Metadata: `event_id` (the pipeline's, as in `wake_word_clip`), `variant`, `sample_rate`, `duration_s`,
`start_epoch_ms` / `end_epoch_ms` (phone clock), `trimmed_s` (requests over 20 s keep their end),
`aec_active`, `app_build`, `output_key`, `echo_cancellation`, `mic_source`. The assistant's own voice
is not in the echo reference of any variant. Lost arbitrations and TTS-only pipelines send nothing.

## Wake word verifier (feature `wake_word_verifier`)

A second model, trained on the household's real and false wake words, checks each detection of an
openWakeWord engine before the wake sound plays and before the arbitration, so a false wake can't win
over a real one on another device. It reads the same embeddings as the wake word model:
input float32 `[1, 16, 96]` (16 embeddings of 80 ms), output float32 `[1, 1]` (0–1). At the detection
frame k it is run on the windows ending at k-2, k-1 and k, and the score is the highest; nothing heard
after the detection is used. It runs on frames that reach the wake word threshold, and on frames
from 0.25 up (near misses), whose score is only reported.

- Model: a `.tflite` in the custom folder `verificador` (HA lists it in `custom_files.verificador`).
  As with sounds, a new model must come under a new file name.
- Settings: `verifier_mode` `off` | `observe` (default: scored and reported, never blocks) | `block`;
  `verifier_threshold` (0–1, default 0.5; only used by `block`); `verifier_model` (file name, with or
  without `.tflite`; empty = the newest file in the folder).
- Status `wake_word_detection` gains `verifier`: `{score, threshold, mode, decision, ms, model}`, with
  `decision` = `pass` | `blocked` | `off` | `no_model` (no model, or it failed: the detection goes on).
- Status `wake_word_near_miss` carries the same `verifier` object when the peak was 0.25 or more,
  with `decision` = `near_miss` (never blocks or wakes anything).
- Near-miss duck (feature `near_miss_duck`): a near miss of 0.25 or more while Sendspin music plays
  lowers the music to the ducking volume for 3 s, with no sound or screen, so a second try is heard.
  Setting `near_miss_duck` `on` | `off` | `auto` (default: on wherever `verifier_mode` is not `off`).
  `wake_word_near_miss` gains `ducked` (true when the duck was asked for; the player leaves the music
  alone if something else already holds it down). Not while responding, listening or recording the room.
- When blocked: status `wake_word_blocked` `{event_id, timestamp, wake_word, wake_word_id, wake_score,
  verifier_score, threshold, ms, model, music_playing, level}`; no sound, no listening, no arbitration.
  With wake word clips on, its clip is sent with outcome `verifier_blocked`.
- Interruptions (a wake word heard while the assistant responds): status `wake_word_interrupt`
  (detection fields + `verifier`, `interrupted`, `verifier_interrupt`). Blocked only in `block` mode with
  the setting `verifier_interrupt` on (default off). Feature `verifier_interrupt`.
- `capabilities` → `verifier`: `{mode, model, loaded, error}` (`error` = `no_model` or the load error), as
  the engine last found it; the file and mode are checked every ~10 s while listening, so a new model
  loads soon after it arrives. Feature `verifier_status`.
- Not checked: manual wakes, the wake word that stops a sounding alarm, and microWakeWord.

## microWakeWord observed next to openWakeWord (feature `mww_observe`)

Only to compare the two engines on real audio: microWakeWord never decides anything (the openWakeWord
engine still detects, plays the wake sound and arbitrates).
- Settings: `mww_mode` `off` (default) | `observe`; `mww_word` and `mww_verifier` name models in the
  custom `microwakeword` folder (with or without `.tflite`/`.json`; each needs its `.json` with
  `micro.probability_cutoff` and `micro.sliding_window_size`).
- Features: the app's native micro frontend (same configuration as ESPHome's micro_wake_word), quantized
  to int8 exactly as ESPHome does: `clamp((u * 256 + 333) / 666 - 128)`.
- Every wake word clip's `detection` gains `mww`: `{palavra, verificador}`, each `{modelo, disparou, pico,
  ms_desde_v3, corte, pontos}` around the openWakeWord detection (word: -1.0 s to +0.5 s; verifier:
  -0.3 s to +0.09 s).
- A word firing with no openWakeWord detection within 1 s gets its own clip, outcome `mww_so`.
- Every wake word clip carries `bipe`: `{tocou, ms_desde_deteccao}`: whether the wake sound was started
  for that detection (also for a near miss the arbiter later handed to this device) and how many ms after
  the detection; `tocou` false and `ms_desde_deteccao` null when no sound played (blocked, near miss,
  `mww_so`, or wake sound `none`).
- `capabilities` → `mww.mode` follows `mww_mode` at once, also when only the mode changes (same models).
- `mww_sozinho` (default off), `mww_sozinho_corte` (0.97), `mww_sozinho_verificador` (default off): a word
  firing judged `mww_so` (no openWakeWord detection within 1 s) whose peak reached the cutoff wakes as a
  detection of its own (`wake_word_id` `mww`, `verifier.decision` `mww_sozinho`), with the mWW verifier
  model also required to fire (-0.3 s to +0.5 s) when `mww_sozinho_verificador` is on. It then goes on
  as any detection: preroll, HA's verdict, wake sound, arbitration. Not while responding, sounding an
  alarm or recording the room (it stays an `mww_so` clip).

## Verifier threshold with music and HA's rescue (casa fork)
- `verifier_threshold_music`: the verifier threshold while music plays; negative or null = `verifier_threshold`
  (default). The `threshold` reported in `verifier` and `wake_word_blocked` is the one in force.
- `preroll_resgate` (default off, needs `preroll_send` and `preroll_wait`): a detection the verifier or the
  vote turned down still waits for HA's verdict (up to `preroll_max_wait_ms`); approved = it goes on with
  the wake sound, `verifier.decision` `rescued_ha`; refused or no verdict in time = `verifier_blocked`.
- `capabilities` → `mww`: `{mode, word, verifier, loaded, error}`. Any failure of the observer (an `Error`
  from the native side included) turns it off until the app restarts (`mode` `failed`, `error` set); it
  never takes the wake word engine down. Release builds keep the native frontend's JNI classes
  (`microfeatures/consumer-rules.pro`).

## Client app (flavor `cliente`)

The same code builds two apps (Gradle flavor dimension `uso`):
- `satelite` (default, package `com.msp1974.vacompanion`): the dedicated satellite phone, as before.
- `cliente` (package `com.msp1974.vacompanion.cliente`, name "Itakuá"): for a person's own phone, installable
  next to the satellite app. Not a home screen, no device admin/owner, no update-restart receiver, no
  write-settings, install-packages or all-packages permissions; not shown over the lock screen.
  It listens for the wake word only while the app is on screen, unless the setting `listen_always` is on
  (the foreground service notification stays as always). A talk button (bottom left) starts listening
  without the wake word (same path as HA's `wake` action).
- `capabilities` → `client_app` (true/false) and `listen_always`. Feature `client_app`.
- Build tasks carry the flavor: `assembleSateliteRelease`, `assembleClienteRelease`,
  `testSateliteDebugUnitTest`.

## Music player page (`player_url`)

- Sign of life (feature `player_alive`): a page that calls `window.VacaPlayer.vivo()` every minute and then
  stays silent for 5 min is taken as frozen or stuck: the app resumes the WebView timers and reloads it
  (with the usual back-off). Pages that never call it are not watched this way.
- Log (feature `player_log`): page console lines starting with `[jarvis-spotify]`, and the reason for each
  reload by the app, go to HA as status `player_log` `{timestamp, message, state}` (at most 30 per 10 min).
- Reload (feature `reload_player`): action `reload-player` (no payload) from HA, or `window.VacaPlayer.recarregar(motivo)`
  from the page, starts the page over in a fresh WebView at once (no back-off); the reason goes to `player_log`.

## Health

- `capabilities` → `satellite_running`: whether the voice satellite itself runs (the app can be
  connected to HA with it stopped).
- Status `app_crash` (feature `app_crash`): sent once, ~5 s after the satellite starts again, when the
  app crashed and restarted itself: `at_ms`, `thread`, `exception`, `message`, `root_cause`, `stack`
  (first 8 frames), `app_build`, `crashes_total`. Without it a crash only shows in logcat.

- Action `play-sound` (feature `play_sound`), payload `{"kind": "wake" | "thinking" | "alarm",
  "seconds": N}`: plays the sound in use the way it plays for real (the wake sound through the
  same player, the thinking sound with its intro, the alarm through the alarm player without
  changing the alarm setting or the screen). The looping ones stop after `seconds` (default 4,
  1–10). Never over an interaction or a real alarm. Reply: status `sound_test`
  `{kind, sound, result: played | none | busy}`.
- Action `update-custom-files` (feature `update_custom_files`): downloads the custom files HA
  listed in the latest settings (`custom_files`) now, instead of only when the satellite starts,
  then sends capabilities with the new sounds. A file is only fetched under a new name: a changed
  sound must be published under another file name.

## Other extensions (by feature name)

`thinking_sound`, `thinking_intro_sound`, `thinking_delay`, `voice_gain`, `wake_word_clips`,
`wake_word_threshold_music`, `local_end_of_speech`, `finished_speaking_detection`, `assist_indicator`,
`indicator_prompt`, `wake_word_detection`, `wake_word_near_miss`, `ambient_capture`
(`capture_ambient` / `capture_stop`), `level_offset_db`, `mic_source`, `mic_auto_switch`,
`output_auto_switch`, `conversation_ducking`, `chat_drawer`, `bt_keep_alive`, `bt_battery`,
`player_url`, `no_barge_in`, `install_update` + `install_update_report` (silent update on a device-owner
phone, checked by sha256), `remove_accounts`. The code of each is found by its key in
`satellite/Satellite.kt` and `settings/Settings.kt`.

## Code

`audio/Measure.kt` (FFT, sweep, K-weighting, correlation — unit tested), `audio/TestTone.kt`,
`audio/MeasureMode.kt` (+ `RawMic`), `audio/LayerVolume.kt`, `audio/VoiceEq.kt`,
`audio/WebRtcMicProcessor.kt` (reference delay, echo test), `satellite/Satellite.kt`
(`handlePlayTest`, `startMeasureMode`, `applyOutputAec`, `sendOutputStatus`).
