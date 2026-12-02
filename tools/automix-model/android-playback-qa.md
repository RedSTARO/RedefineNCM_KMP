# Smart transitions: verify what actually played

Settings distinguishes the **plan for the current pair** from the **last overlap observed in this app session**. The latter only changes after the player reports a running blend with nonzero progress: it does not treat arming a plan or an ordinary queue advance as a mix, and does not retain song IDs. “Model ready” only means the accelerator passed a test inference. In Now Playing, the transition label is driven by that live two-deck blend: **Smart transition** means beat matching, **Crossfade** does not. An ordinary queue advance can happen without either. The default mode remains Off.

## Reproduce without a phone, account or external music

Use a disposable Android 16 x86_64 AVD with an **empty debug-app queue**. From the repository root, in PowerShell (Python with NumPy and an `ffmpeg` with `libmp3lame` on PATH):

```powershell
# Use exactly the serial of the test AVD. Never use connectedAndroidTest or an unqualified adb.
$avd = 'emulator-5584'
if ($avd -notmatch '^emulator-\d+$' -or (adb -s $avd shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'A disposable emulator is required' }
$pkg = 'com.leejlredstar.redefinencm.kmp.debug'
$qa = 'build/automix-qa/audio'
python tools/automix-model/synth_transition_fixtures.py $qa  # fresh output directory; or --ffmpeg PATH
.\gradlew.bat :androidApp:assembleDebug :androidApp:assembleDebugAndroidTest
adb -s $avd install -r -t androidApp/build/outputs/apk/debug/androidApp-universal-debug.apk
adb -s $avd install -r -t androidApp/build/outputs/apk/androidTest/debug/androidApp-debug-androidTest.apk
adb -s $avd shell run-as $pkg mkdir -p no_backup/automix cache
foreach ($bpm in 120,122) {
    adb -s $avd push "$qa/beat-$bpm.mp3" "/data/local/tmp/automix-$bpm.mp3"
    adb -s $avd shell "run-as $pkg sh -c 'cat > cache/automix-$bpm.mp3' < /data/local/tmp/automix-$bpm.mp3"
}
$model = 'beat_this_small0_t750.tflite'
adb -s $avd push "shared/src/beatModel/android/automix/$model" "/data/local/tmp/$model"
adb -s $avd shell "run-as $pkg sh -c 'cat > no_backup/automix/$model' < /data/local/tmp/$model"
adb -s $avd shell am instrument -w -r -e automixLocal true -e class com.leejlredstar.redefinencm.kmp.SmartTransitionPlaybackTest "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $avd logcat -d -s 'SmartTransitionTest:I' '*:S'
```

The [instrumentation suite](../../androidApp/src/androidTest/kotlin/com/leejlredstar/redefinencm/kmp/SmartTransitionPlaybackTest.kt) separates three questions:

- **Will the next two handovers actually happen?** A three-item queue plays from a saved position in A with SMART enabled, no analysis URLs, and no subsequent transport actions. Both A→B and B→C must show a mid-fade gain, change the active ExoPlayer, and advance the playback occurrence exactly once.
- **Can Media3 execute a tempo-matched plan?** The controlled-plan test supplies the timings. It tests Android's tempo ramp and deck handover, not model inference.
- **Can this device actually build and play a beat-matched mix?** The opt-in test imports the two synthetic MP3s into MediaStore, checks their decoded windows, tempo and grid provenance, and adds an 8-second WAV between them. The production smart-playlist service must move the short track behind the compatible pair (0 → 1 measured adjacent matches), without modifying the queue during preview. Playback must execute the exact analyzed plan with a measurable tempo ramp and two active decks, then advance naturally to the short track. An unavailable model must use the local audio rhythm path on these fixtures, not a plain crossfade. Add `-e automixRequireAccelerator true` **before the runner argument** to require actual GPU inference; local rhythm then fails this particular gate. Staging the pinned model tests the loader offline, not mirror availability.

Check the JUnit summary and skip codes, not the shell exit code. With `automixLocal=true` all three tests must execute; an ignored/assumption-failed test is not evidence. These are media-clock/volume/session assertions, not microphone recordings.

## Independent end-to-end model check

On a supported accelerated desktop, reuse the same MP3s and the repository ONNX weights (no network or supplied grids):

```powershell
$audio = (Resolve-Path build/automix-qa/audio).Path
$out = (New-Item -ItemType Directory -Force build/automix-qa/render).FullName
.\gradlew.bat "-Dredefinencm.harness.audio=$audio" "-Dredefinencm.harness.out=$out" :shared:jvmTest --tests '*SmartTransitionHarnessTest*'
```

The [harness](../../shared/src/jvmTest/kotlin/com/leejlredstar/redefinencm/kmp/transition/SmartTransitionHarnessTest.kt) prints the actual accelerator, BPMs, plan and output WAV. This verifies the desktop backend, not Android's GPU driver.

## Results on the regression fixtures

| Check | Before | With the repair |
|---|---|---|
| Three 32 s tracks, Android 16 | Only A→B mixed; B→C advanced normally | Both pairs overlapped for 6 s; the active deck changed at about 3 s in each |
| Local 96.6 s MP3 via MediaStore | Media3 treated `EBADF` as EOF: 566 ms of head, empty tail | 0–45.0 s of head and 51.64–96.57 s of tail |
| Smart mix from two local MP3s and an 8 s WAV, Android 16 | The short track separated the compatible pair | Reordered `[0, 1, 2]` to `[0, 2, 1]`; measured 120.00 → 121.99 BPM from local rhythm, executed a 7.869 s beat-matched overlap at about 1.0166×, and naturally advanced to the short track |
| Same 120/122 BPM MP3s, Windows DirectML | Not used to establish the Android baseline | RTX 4060, CPU model fallback disabled: 120.0 and 122.0 BPM, 1.0168× outgoing rate, 7.867 s beat-matched overlap rendered to WAV |

LiteRT 2.2.0 on the software-rendered AVD failed GPU compilation. A second AVD with host-GPU GLES 3.1 compiled all 1,158 ops into one OpenGL partition but could not allocate the input `GlBuffer`; neither result counts as inference. The distributed build does not bundle a vendor NPU runtime. No physical device, provider account, live CDN track or speaker output was tested.

### Why a runtime upgrade was not shipped

An isolated A/B with LiteRT **2.4.1 + its separate `litert-gpu` artifact** did run the whole model on the host-GPU AVD. Despite the successful warm-up, it estimated roughly **115.47/177.05 BPM** for the known 120/122 pair. Neither requesting FP32 nor additionally selecting buffer-backed internal storage corrected it. The strict instrumentation assertions rejected it; no tolerance was loosened and 2.2.0 remains pinned.

For two 15 s music windows the Android Mel arrays matched an independent reconstruction from the decoded PCM. Given those **identical input bytes**, the pinned TFLite weights on the host reference interpreter and the desktop ONNX/DirectML model agreed on the sign of all 1,500 logits per window (max absolute differences 0.017 and 0.010). The AVD's GL output agreed with the TFLite reference on only 87.6% and 89.3% (max differences 12.1 and 12.3). The CPU interpreter was an offline QA reference only, not an app backend. This distinguishes a runtime/driver-path problem in that configuration from a bad BPM label or wrongly sampled MP3; it is not a conclusion about hardware OpenCL devices.

**Acceptance for a future Android backend:** compare non-silent identical-input logits with the pinned reference, then pass the strict local-file test through the actual deck swap. Enumeration, partition counts, a zero-input warm-up, and a green fallback test are not substitutes.
