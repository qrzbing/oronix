package today.honkai.oronix.platform;

public final class AudioFocusLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkGain(float expected, float actual, String msg) {
        if (Math.abs(expected - actual) > 1e-6f) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testPolicyNormalizationAndGainMatrix() {
        checkEq(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.normalizePolicy(null), "null -> standard");
        checkEq(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.normalizePolicy(""), "empty -> standard");
        checkEq(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.normalizePolicy("bogus"), "unknown -> standard");
        checkEq(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.normalizePolicy("standard"), "standard");
        checkEq(AudioFocusLogic.POLICY_DUCK_ONLY, AudioFocusLogic.normalizePolicy("duck_only"), "duck_only");
        checkEq(AudioFocusLogic.POLICY_IGNORE, AudioFocusLogic.normalizePolicy("ignore"), "ignore");

        /* Standard policy */
        checkGain(1.0f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.FocusChange.GAIN), "std GAIN");
        checkGain(0.25f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.FocusChange.LOSS_TRANSIENT_CAN_DUCK), "std CAN_DUCK");
        checkGain(0.0f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.FocusChange.LOSS_TRANSIENT), "std LOSS_TRANSIENT");
        checkGain(0.0f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_STANDARD, AudioFocusLogic.FocusChange.LOSS), "std LOSS");

        /* Duck-only policy never mutes */
        checkGain(1.0f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_DUCK_ONLY, AudioFocusLogic.FocusChange.GAIN), "duck GAIN");
        checkGain(0.25f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_DUCK_ONLY, AudioFocusLogic.FocusChange.LOSS_TRANSIENT_CAN_DUCK), "duck CAN_DUCK");
        checkGain(0.25f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_DUCK_ONLY, AudioFocusLogic.FocusChange.LOSS_TRANSIENT), "duck LOSS_TRANSIENT");
        checkGain(0.25f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_DUCK_ONLY, AudioFocusLogic.FocusChange.LOSS), "duck LOSS");

        /* Ignore policy stays full */
        checkGain(1.0f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_IGNORE, AudioFocusLogic.FocusChange.LOSS), "ignore LOSS");
        checkGain(1.0f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_IGNORE, AudioFocusLogic.FocusChange.LOSS_TRANSIENT), "ignore LOSS_TRANSIENT");
        checkGain(1.0f, AudioFocusLogic.focusGainFor(AudioFocusLogic.POLICY_IGNORE, AudioFocusLogic.FocusChange.LOSS_TRANSIENT_CAN_DUCK), "ignore CAN_DUCK");
    }

    private static void testStandardLifecycleAndDebounce() {
        AudioFocusLogic sm = new AudioFocusLogic();
        checkEq(AudioFocusLogic.POLICY_STANDARD, sm.policy(), "default policy is standard");
        checkGain(1.0f, sm.currentTargetGain(), "initial gain 1.0");

        /* 0 -> 1 requests focus and listens for noisy */
        AudioFocusLogic.Decision d = sm.onActiveStreamsChanged(true);
        check(d.requestFocus && !d.abandonFocusNow && !d.scheduleAbandon && !d.cancelAbandon, "0->1 requests focus");
        check(d.listenNoisy && !d.showNoisyNotif, "0->1 listens noisy without notif");
        checkGain(1.0f, d.targetGain, "0->1 full gain");

        /* Duplicate active is a no-op */
        d = sm.onActiveStreamsChanged(true);
        check(!d.requestFocus && !d.abandonFocusNow && d.listenNoisy, "duplicate active no-op");

        /* Focus granted */
        d = sm.onFocusRequestResult(true, false);
        check(sm.isFocusHeld(), "focus held after grant");
        checkGain(1.0f, d.targetGain, "granted -> full gain");

        /* Transient duck -> 0.25 -> GAIN -> 1.0 */
        d = sm.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS_TRANSIENT_CAN_DUCK);
        checkGain(0.25f, d.targetGain, "can duck -> 0.25");
        check(sm.isFocusHeld() && !d.abandonFocusNow, "can duck keeps focus");
        d = sm.onAudioFocusChange(AudioFocusLogic.FocusChange.GAIN);
        checkGain(1.0f, d.targetGain, "regain -> 1.0");

        /* Transient loss -> 0.0 -> GAIN -> 1.0 */
        d = sm.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS_TRANSIENT);
        checkGain(0.0f, d.targetGain, "loss transient -> 0.0");
        check(sm.isFocusHeld() && !d.abandonFocusNow, "loss transient keeps focus");
        d = sm.onAudioFocusChange(AudioFocusLogic.FocusChange.GAIN);
        checkGain(1.0f, d.targetGain, "regain after transient -> 1.0");

        /* 1 -> 0 unregisters noisy and schedules 3s abandon */
        d = sm.onActiveStreamsChanged(false);
        check(!d.listenNoisy && !d.showNoisyNotif && d.scheduleAbandon && !d.abandonFocusNow, "1->0 schedules debounce abandon");
        check(sm.isAbandonPending() && sm.isFocusHeld(), "abandon pending while focus still held");

        /* Quick restart (0 -> 1 within 3s) cancels debounce and reuses held focus without re-requesting */
        d = sm.onActiveStreamsChanged(true);
        check(d.cancelAbandon && !d.requestFocus && !d.abandonFocusNow && d.listenNoisy, "restart within 3s cancels abandon");
        check(!sm.isAbandonPending() && sm.isFocusHeld(), "no longer pending");

        /* Stale debounce timer firing after restart must be ignored */
        d = sm.onAbandonDebounceElapsed();
        check(!d.abandonFocusNow && sm.isFocusHeld(), "stale timer ignored");

        /* Real 1 -> 0 followed by 3s elapsed abandons focus */
        d = sm.onActiveStreamsChanged(false);
        check(d.scheduleAbandon && !d.abandonFocusNow, "second 1->0 schedules abandon");
        d = sm.onAbandonDebounceElapsed();
        check(d.abandonFocusNow && !sm.isFocusHeld() && !sm.isAbandonPending(), "3s elapsed abandons focus");
        checkGain(1.0f, d.targetGain, "gain reset to 1.0 after abandon");
    }

    private static void testPermanentLossAndDelayedGrant() {
        AudioFocusLogic sm = new AudioFocusLogic(AudioFocusLogic.POLICY_STANDARD);
        sm.onActiveStreamsChanged(true);

        /* Delayed focus grant (e.g., phone call active): muted while waiting for GAIN */
        AudioFocusLogic.Decision d = sm.onFocusRequestResult(false, true);
        check(sm.isFocusHeld(), "delayed keeps focusHeld");
        checkGain(0.0f, d.targetGain, "delayed under standard -> 0.0");

        d = sm.onAudioFocusChange(AudioFocusLogic.FocusChange.GAIN);
        checkGain(1.0f, d.targetGain, "delayed GAIN restores 1.0");

        /* Permanent LOSS mutes and drops focusHeld so next 0->1 re-requests */
        d = sm.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS);
        checkGain(0.0f, d.targetGain, "permanent LOSS -> 0.0");
        check(d.abandonFocusNow && !sm.isFocusHeld(), "permanent LOSS abandons stale request");

        /* Stop -> start must re-request focus */
        d = sm.onActiveStreamsChanged(false);
        check(!d.scheduleAbandon && !d.abandonFocusNow, "1->0 after permanent loss does not schedule abandon");
        checkGain(1.0f, d.targetGain, "1->0 clears loss attenuation");

        d = sm.onActiveStreamsChanged(true);
        check(d.requestFocus, "0->1 re-requests focus after prior permanent loss");

        /* Request FAILED under standard -> muted, not held */
        d = sm.onFocusRequestResult(false, false);
        check(!sm.isFocusHeld(), "failed request not held");
        checkGain(0.0f, d.targetGain, "failed request under standard -> 0.0");
    }

    private static void testDuckOnlyAndIgnorePolicies() {
        /* POLICY_DUCK_ONLY */
        AudioFocusLogic duck = new AudioFocusLogic(AudioFocusLogic.POLICY_DUCK_ONLY);
        AudioFocusLogic.Decision d = duck.onActiveStreamsChanged(true);
        check(d.requestFocus, "duck_only requests focus");
        d = duck.onFocusRequestResult(false, true);
        checkGain(0.25f, d.targetGain, "duck_only delayed -> 0.25 (never mute)");
        d = duck.onAudioFocusChange(AudioFocusLogic.FocusChange.GAIN);
        checkGain(1.0f, d.targetGain, "duck_only GAIN -> 1.0");
        d = duck.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS_TRANSIENT);
        checkGain(0.25f, d.targetGain, "duck_only LOSS_TRANSIENT -> 0.25");
        d = duck.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS);
        checkGain(0.25f, d.targetGain, "duck_only permanent LOSS -> 0.25");
        check(d.abandonFocusNow && !duck.isFocusHeld(), "duck_only LOSS drops focusHeld");

        /* POLICY_IGNORE: never requests focus, still respects becomingNoisy soft-mute */
        AudioFocusLogic ign = new AudioFocusLogic(AudioFocusLogic.POLICY_IGNORE);
        d = ign.onActiveStreamsChanged(true);
        check(!d.requestFocus && !d.abandonFocusNow && d.listenNoisy, "ignore never requests focus, listens noisy");
        checkGain(1.0f, d.targetGain, "ignore full gain");

        d = ign.onBecomingNoisy();
        checkGain(0.0f, d.targetGain, "ignore still soft-mutes on noisy");
        check(d.showNoisyNotif && ign.isNoisyMuted(), "ignore shows noisy notif");

        d = ign.onUserRestoreAudio();
        checkGain(1.0f, d.targetGain, "ignore user restore -> 1.0");
        check(!d.requestFocus && !d.showNoisyNotif && !ign.isNoisyMuted(), "ignore restore does not request focus");

        d = ign.onActiveStreamsChanged(false);
        check(!d.scheduleAbandon && !d.abandonFocusNow && !d.listenNoisy, "ignore 1->0 has nothing to abandon");
    }

    private static void testBecomingNoisyInteractions() {
        AudioFocusLogic sm = new AudioFocusLogic(AudioFocusLogic.POLICY_STANDARD);

        /* Becoming noisy when inactive is ignored */
        AudioFocusLogic.Decision d = sm.onBecomingNoisy();
        check(!sm.isNoisyMuted() && !d.showNoisyNotif, "noisy ignored when inactive");
        checkGain(1.0f, d.targetGain, "gain stays 1.0 when inactive");

        /* Active playback -> becoming noisy -> muted + notif */
        sm.onActiveStreamsChanged(true);
        sm.onFocusRequestResult(true, false);
        d = sm.onBecomingNoisy();
        check(sm.isNoisyMuted() && d.showNoisyNotif && d.listenNoisy, "noisy mutes and shows notif");
        checkGain(0.0f, d.targetGain, "noisy gain 0.0");

        /* Focus GAIN after transient duck MUST NOT accidentally unmute noisy-muted audio! */
        sm.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS_TRANSIENT_CAN_DUCK);
        d = sm.onAudioFocusChange(AudioFocusLogic.FocusChange.GAIN);
        checkGain(0.0f, d.targetGain, "focus GAIN must keep noisy mute intact");
        check(d.showNoisyNotif && sm.isNoisyMuted(), "noisy notif stays visible");

        /* User taps Restore Audio -> unmutes to 1.0 and hides notif */
        d = sm.onUserRestoreAudio();
        checkGain(1.0f, d.targetGain, "user restore -> 1.0");
        check(!d.showNoisyNotif && !sm.isNoisyMuted() && !d.requestFocus, "restore clears notif, keeps focus");

        /* Noisy while permanently lost focus -> user restore clears mute AND re-requests focus */
        sm.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS);
        sm.onBecomingNoisy();
        d = sm.onUserRestoreAudio();
        check(d.requestFocus && !d.showNoisyNotif && !sm.isNoisyMuted(), "restore re-requests lost focus");
        d = sm.onFocusRequestResult(true, false);
        checkGain(1.0f, d.targetGain, "restored + focus granted -> 1.0");

        /* Noisy muted then streams stop (1 -> 0) -> auto-clears noisy mute & hides notif */
        sm.onBecomingNoisy();
        d = sm.onActiveStreamsChanged(false);
        check(!sm.isNoisyMuted() && !d.showNoisyNotif && !d.listenNoisy && d.scheduleAbandon, "1->0 cancels noisy notif");
    }

    private static void testLivePolicySwitchingAndReset() {
        AudioFocusLogic sm = new AudioFocusLogic(AudioFocusLogic.POLICY_STANDARD);
        sm.onActiveStreamsChanged(true);
        sm.onFocusRequestResult(true, false);
        sm.onAudioFocusChange(AudioFocusLogic.FocusChange.LOSS_TRANSIENT);
        checkGain(0.0f, sm.currentTargetGain(), "muted on transient loss in standard");

        /* Switch standard -> duck_only while in LOSS_TRANSIENT immediately lifts gain to 0.25 */
        AudioFocusLogic.Decision d = sm.onPolicyChanged(AudioFocusLogic.POLICY_DUCK_ONLY);
        checkGain(0.25f, d.targetGain, "standard -> duck_only lifts to 0.25");
        check(!d.requestFocus && !d.abandonFocusNow && sm.isFocusHeld(), "keeps held focus");

        /* Switch duck_only -> standard returns to 0.0 */
        d = sm.onPolicyChanged(AudioFocusLogic.POLICY_STANDARD);
        checkGain(0.0f, d.targetGain, "duck_only -> standard returns to 0.0");

        /* Switch standard -> ignore abandons focus and lifts gain to 1.0 (unless noisy muted) */
        d = sm.onPolicyChanged(AudioFocusLogic.POLICY_IGNORE);
        check(d.abandonFocusNow && !sm.isFocusHeld(), "-> ignore abandons focus");
        checkGain(1.0f, d.targetGain, "-> ignore restores 1.0");

        /* Noisy mute preserved across policy switch to ignore */
        sm.onBecomingNoisy();
        d = sm.onPolicyChanged(AudioFocusLogic.POLICY_STANDARD);
        check(d.requestFocus && d.showNoisyNotif && sm.isNoisyMuted(), "ignore -> standard requests focus & keeps noisy mute");
        checkGain(0.0f, d.targetGain, "stays muted while noisy");
        sm.onFocusRequestResult(true, false);
        checkGain(0.0f, sm.currentTargetGain(), "still muted after grant while noisy");

        /* Reset cleans everything and abandons held focus */
        d = sm.reset();
        check(d.abandonFocusNow && !d.listenNoisy && !d.showNoisyNotif && !sm.isFocusHeld() && !sm.isStreamsActive(), "reset cleans state");
        checkGain(1.0f, d.targetGain, "reset restores 1.0 gain");
    }

    private static void testMicPolicyAndPresets() {
        checkEq(AudioFocusLogic.MIC_PRESET_VOICE_COMM, AudioFocusLogic.normalizeMicPreset(null), "null preset -> voice_comm");
        checkEq(AudioFocusLogic.MIC_PRESET_VOICE_COMM, AudioFocusLogic.normalizeMicPreset(""), "empty preset -> voice_comm");
        checkEq(AudioFocusLogic.MIC_PRESET_VOICE_COMM, AudioFocusLogic.normalizeMicPreset("unknown"), "unknown preset -> voice_comm");
        checkEq(AudioFocusLogic.MIC_PRESET_VOICE_COMM, AudioFocusLogic.normalizeMicPreset("voice_comm"), "voice_comm");
        checkEq(AudioFocusLogic.MIC_PRESET_GENERIC, AudioFocusLogic.normalizeMicPreset("generic"), "generic");
        checkEq(AudioFocusLogic.MIC_PRESET_UNPROCESSED, AudioFocusLogic.normalizeMicPreset("unprocessed"), "unprocessed");

        checkEq(AudioFocusLogic.MIC_PRESET_NATIVE_VOICE_COMM, AudioFocusLogic.micPresetNativeCode(null), "native voice_comm");
        checkEq(AudioFocusLogic.MIC_PRESET_NATIVE_GENERIC, AudioFocusLogic.micPresetNativeCode("generic"), "native generic");
        checkEq(AudioFocusLogic.MIC_PRESET_NATIVE_UNPROCESSED, AudioFocusLogic.micPresetNativeCode("unprocessed"), "native unprocessed");

        check(!AudioFocusLogic.isEffectiveMicEnabled(false, false), "off + no perm -> disabled");
        check(!AudioFocusLogic.isEffectiveMicEnabled(false, true), "off + perm -> disabled");
        check(!AudioFocusLogic.isEffectiveMicEnabled(true, false), "on + no perm -> disabled");
        check(AudioFocusLogic.isEffectiveMicEnabled(true, true), "on + perm -> enabled");

        /* API 29-35 least-privilege FGS typing matrix */
        checkEq(AudioFocusLogic.FgsMode.LEGACY_TWO_ARG, AudioFocusLogic.desiredFgsMode(29, false), "API 29 off");
        checkEq(AudioFocusLogic.FgsMode.LEGACY_TWO_ARG, AudioFocusLogic.desiredFgsMode(29, true), "API 29 on");
        check(!AudioFocusLogic.desiredFgsMode(29, false).includesMicrophone(), "API 29 legacy flag");

        checkEq(AudioFocusLogic.FgsMode.NONE, AudioFocusLogic.desiredFgsMode(30, false), "API 30 off -> NONE (never MANIFEST!)");
        checkEq(AudioFocusLogic.FgsMode.MICROPHONE, AudioFocusLogic.desiredFgsMode(30, true), "API 30 on -> MICROPHONE");
        checkEq(AudioFocusLogic.FgsMode.NONE, AudioFocusLogic.desiredFgsMode(33, false), "API 33 off -> NONE");
        checkEq(AudioFocusLogic.FgsMode.MICROPHONE, AudioFocusLogic.desiredFgsMode(33, true), "API 33 on -> MICROPHONE");

        checkEq(AudioFocusLogic.FgsMode.SPECIAL_USE, AudioFocusLogic.desiredFgsMode(34, false), "API 34 off -> SPECIAL_USE");
        checkEq(AudioFocusLogic.FgsMode.SPECIAL_USE_AND_MICROPHONE, AudioFocusLogic.desiredFgsMode(34, true), "API 34 on -> SPECIAL_USE|MICROPHONE");
        checkEq(AudioFocusLogic.FgsMode.SPECIAL_USE_AND_MICROPHONE, AudioFocusLogic.desiredFgsMode(35, true), "API 35 on -> SPECIAL_USE|MICROPHONE");
        check(AudioFocusLogic.FgsMode.MICROPHONE.includesMicrophone(), "MICROPHONE includes mic");
        check(AudioFocusLogic.FgsMode.SPECIAL_USE_AND_MICROPHONE.includesMicrophone(), "SPECIAL_USE_AND_MICROPHONE includes mic");
        check(!AudioFocusLogic.FgsMode.SPECIAL_USE.includesMicrophone(), "SPECIAL_USE excludes mic");
        check(!AudioFocusLogic.FgsMode.NONE.includesMicrophone(), "NONE excludes mic");

        checkEq(AudioFocusLogic.FgsMode.LEGACY_TWO_ARG, AudioFocusLogic.fallbackFgsMode(29), "API 29 fallback");
        checkEq(AudioFocusLogic.FgsMode.NONE, AudioFocusLogic.fallbackFgsMode(33), "API 33 fallback -> NONE");
        checkEq(AudioFocusLogic.FgsMode.SPECIAL_USE, AudioFocusLogic.fallbackFgsMode(34), "API 34 fallback -> SPECIAL_USE");

        check(!AudioFocusLogic.shouldRefreshViaNotify(false, null, AudioFocusLogic.FgsMode.SPECIAL_USE), "initial must startForeground");
        check(!AudioFocusLogic.shouldRefreshViaNotify(true, AudioFocusLogic.FgsMode.SPECIAL_USE,
            AudioFocusLogic.FgsMode.SPECIAL_USE_AND_MICROPHONE), "promotion must startForeground");
        check(!AudioFocusLogic.shouldRefreshViaNotify(true, AudioFocusLogic.FgsMode.SPECIAL_USE_AND_MICROPHONE,
            AudioFocusLogic.FgsMode.SPECIAL_USE), "demotion must startForeground");
        check(AudioFocusLogic.shouldRefreshViaNotify(true, AudioFocusLogic.FgsMode.SPECIAL_USE,
            AudioFocusLogic.FgsMode.SPECIAL_USE), "unchanged mode refreshes via NotificationManager.notify");
    }

    public static void main(String[] args) {
        testPolicyNormalizationAndGainMatrix();
        testStandardLifecycleAndDebounce();
        testPermanentLossAndDelayedGrant();
        testDuckOnlyAndIgnorePolicies();
        testBecomingNoisyInteractions();
        testLivePolicySwitchingAndReset();
        testMicPolicyAndPresets();
        System.out.println("AudioFocusLogicTest: all " + passed + " checks passed");
    }
}
