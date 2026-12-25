package today.honkai.oronix.platform;

/**
 * Pure-JVM AudioFocus, becoming-noisy soft-mute, and opt-in microphone FGS/preset policy.
 * Computes orthogonal host gain (0.0 / 0.25 / 1.0), focus request/abandon actions
 * (0->1 request, 1->0 with 3000ms debounce), noisy receiver lifecycle, muted notification
 * visibility, microphone preset normalization, and API 29-35 foreground service typing
 * with zero Android framework dependency.
 */
public final class AudioFocusLogic {
    public static final String POLICY_STANDARD = "standard";
    public static final String POLICY_DUCK_ONLY = "duck_only";
    public static final String POLICY_IGNORE = "ignore";

    public static final String MIC_PRESET_VOICE_COMM = "voice_comm";
    public static final String MIC_PRESET_GENERIC = "generic";
    public static final String MIC_PRESET_UNPROCESSED = "unprocessed";

    public static final int MIC_PRESET_NATIVE_VOICE_COMM = 0;
    public static final int MIC_PRESET_NATIVE_GENERIC = 1;
    public static final int MIC_PRESET_NATIVE_UNPROCESSED = 2;

    public static final float GAIN_FULL = 1.0f;
    public static final float GAIN_DUCK = 0.25f;
    public static final float GAIN_MUTE = 0.0f;

    public static final long ABANDON_DEBOUNCE_MS = 3000L;

    public enum FocusChange {
        GAIN,
        LOSS,
        LOSS_TRANSIENT,
        LOSS_TRANSIENT_CAN_DUCK
    }

    public static final class Decision {
        public final float targetGain;
        public final boolean requestFocus;
        public final boolean abandonFocusNow;
        public final boolean scheduleAbandon;
        public final boolean cancelAbandon;
        public final boolean listenNoisy;
        public final boolean showNoisyNotif;

        Decision(float targetGain, boolean requestFocus, boolean abandonFocusNow,
                 boolean scheduleAbandon, boolean cancelAbandon,
                 boolean listenNoisy, boolean showNoisyNotif) {
            this.targetGain = targetGain;
            this.requestFocus = requestFocus;
            this.abandonFocusNow = abandonFocusNow;
            this.scheduleAbandon = scheduleAbandon;
            this.cancelAbandon = cancelAbandon;
            this.listenNoisy = listenNoisy;
            this.showNoisyNotif = showNoisyNotif;
        }
    }

    private String policy;
    private boolean streamsActive;
    private boolean focusHeld;
    private boolean abandonPending;
    private FocusChange focusState = FocusChange.GAIN;
    private boolean noisyMuted;

    public AudioFocusLogic() {
        this(POLICY_STANDARD);
    }

    public AudioFocusLogic(String initialPolicy) {
        this.policy = normalizePolicy(initialPolicy);
    }

    public static String normalizePolicy(String raw) {
        if (POLICY_DUCK_ONLY.equals(raw)) return POLICY_DUCK_ONLY;
        if (POLICY_IGNORE.equals(raw)) return POLICY_IGNORE;
        return POLICY_STANDARD;
    }

    public static String normalizeMicPreset(String raw) {
        if (MIC_PRESET_GENERIC.equals(raw)) return MIC_PRESET_GENERIC;
        if (MIC_PRESET_UNPROCESSED.equals(raw)) return MIC_PRESET_UNPROCESSED;
        return MIC_PRESET_VOICE_COMM;
    }

    public static int micPresetNativeCode(String preset) {
        String norm = normalizeMicPreset(preset);
        if (MIC_PRESET_GENERIC.equals(norm)) return MIC_PRESET_NATIVE_GENERIC;
        if (MIC_PRESET_UNPROCESSED.equals(norm)) return MIC_PRESET_NATIVE_UNPROCESSED;
        return MIC_PRESET_NATIVE_VOICE_COMM;
    }

    public enum FgsMode {
        LEGACY_TWO_ARG,
        NONE,
        MICROPHONE,
        SPECIAL_USE,
        SPECIAL_USE_AND_MICROPHONE;

        public boolean includesMicrophone() {
            return this == MICROPHONE || this == SPECIAL_USE_AND_MICROPHONE;
        }
    }

    public static FgsMode desiredFgsMode(int sdkInt, boolean micEffectivelyEnabled) {
        if (sdkInt >= 34) {
            return micEffectivelyEnabled ? FgsMode.SPECIAL_USE_AND_MICROPHONE : FgsMode.SPECIAL_USE;
        }
        if (sdkInt >= 30) {
            return micEffectivelyEnabled ? FgsMode.MICROPHONE : FgsMode.NONE;
        }
        return FgsMode.LEGACY_TWO_ARG;
    }

    public static FgsMode fallbackFgsMode(int sdkInt) {
        if (sdkInt >= 34) return FgsMode.SPECIAL_USE;
        if (sdkInt >= 30) return FgsMode.NONE;
        return FgsMode.LEGACY_TWO_ARG;
    }

    public static boolean shouldRefreshViaNotify(boolean alreadyForeground,
                                                 FgsMode lastMode, FgsMode desiredMode) {
        return alreadyForeground && lastMode != null && desiredMode != null && lastMode == desiredMode;
    }

    public static boolean isEffectiveMicEnabled(boolean prefEnabled, boolean permissionGranted) {
        return prefEnabled && permissionGranted;
    }

    public static float focusGainFor(String policy, FocusChange state) {
        String p = normalizePolicy(policy);
        if (POLICY_IGNORE.equals(p) || state == null || state == FocusChange.GAIN) {
            return GAIN_FULL;
        }
        if (POLICY_DUCK_ONLY.equals(p)) {
            return GAIN_DUCK;
        }
        return state == FocusChange.LOSS_TRANSIENT_CAN_DUCK ? GAIN_DUCK : GAIN_MUTE;
    }

    public String policy() { return policy; }
    public boolean isStreamsActive() { return streamsActive; }
    public boolean isFocusHeld() { return focusHeld; }
    public boolean isAbandonPending() { return abandonPending; }
    public boolean isNoisyMuted() { return noisyMuted; }
    public FocusChange focusState() { return focusState; }

    public float currentTargetGain() {
        if (noisyMuted) return GAIN_MUTE;
        return focusGainFor(policy, focusState);
    }

    private Decision decision(boolean requestFocus, boolean abandonFocusNow,
                              boolean scheduleAbandon, boolean cancelAbandon) {
        return new Decision(
            currentTargetGain(),
            requestFocus,
            abandonFocusNow,
            scheduleAbandon,
            cancelAbandon,
            streamsActive,
            noisyMuted && streamsActive
        );
    }

    public Decision onActiveStreamsChanged(boolean active) {
        if (active == streamsActive) {
            return decision(false, false, false, false);
        }
        streamsActive = active;
        if (active) {
            boolean cancelAb = abandonPending;
            abandonPending = false;
            boolean req = !POLICY_IGNORE.equals(policy) && !focusHeld;
            return decision(req, false, false, cancelAb);
        }
        noisyMuted = false;
        if (focusHeld) {
            abandonPending = true;
            return decision(false, false, true, false);
        }
        focusState = FocusChange.GAIN;
        return decision(false, false, false, false);
    }

    public Decision onAbandonDebounceElapsed() {
        if (streamsActive || !abandonPending) {
            return decision(false, false, false, false);
        }
        abandonPending = false;
        boolean abandonNow = focusHeld;
        focusHeld = false;
        focusState = FocusChange.GAIN;
        return decision(false, abandonNow, false, false);
    }

    public Decision onFocusRequestResult(boolean granted, boolean delayed) {
        if (POLICY_IGNORE.equals(policy)) {
            boolean abandonNow = granted || delayed || focusHeld;
            focusHeld = false;
            focusState = FocusChange.GAIN;
            return decision(false, abandonNow, false, false);
        }
        if (granted) {
            focusHeld = true;
            focusState = FocusChange.GAIN;
        } else if (delayed) {
            focusHeld = true;
            focusState = FocusChange.LOSS_TRANSIENT;
        } else {
            focusHeld = false;
            focusState = FocusChange.LOSS;
        }
        return decision(false, false, false, false);
    }

    public Decision onAudioFocusChange(FocusChange change) {
        if (change == null || POLICY_IGNORE.equals(policy)) {
            return decision(false, false, false, false);
        }
        if (change == FocusChange.LOSS) {
            boolean abandonNow = focusHeld;
            boolean cancelAb = abandonPending;
            focusHeld = false;
            abandonPending = false;
            focusState = streamsActive ? FocusChange.LOSS : FocusChange.GAIN;
            return decision(false, abandonNow, false, cancelAb);
        }
        focusState = change;
        return decision(false, false, false, false);
    }

    /** Soft-mutes on headphone / Bluetooth disconnect while audio is playing (even under POLICY_IGNORE). */
    public Decision onBecomingNoisy() {
        if (!streamsActive) {
            return decision(false, false, false, false);
        }
        noisyMuted = true;
        return decision(false, false, false, false);
    }

    public Decision onUserRestoreAudio() {
        noisyMuted = false;
        boolean req = streamsActive && !POLICY_IGNORE.equals(policy) && !focusHeld;
        if (req) {
            focusState = FocusChange.GAIN;
        }
        return decision(req, false, false, false);
    }

    public Decision onPolicyChanged(String newPolicy) {
        String norm = normalizePolicy(newPolicy);
        if (norm.equals(policy)) {
            return decision(false, false, false, false);
        }
        policy = norm;
        if (POLICY_IGNORE.equals(policy)) {
            boolean abandonNow = focusHeld;
            boolean cancelAb = abandonPending;
            focusHeld = false;
            abandonPending = false;
            focusState = FocusChange.GAIN;
            return decision(false, abandonNow, false, cancelAb);
        }
        boolean req = streamsActive && !focusHeld;
        return decision(req, false, false, false);
    }

    public Decision reset() {
        boolean abandonNow = focusHeld;
        boolean cancelAb = abandonPending;
        streamsActive = false;
        focusHeld = false;
        abandonPending = false;
        focusState = FocusChange.GAIN;
        noisyMuted = false;
        return decision(false, abandonNow, false, cancelAb);
    }
}
