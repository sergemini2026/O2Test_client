package com.local.o2test_client;

import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.view.animation.LinearInterpolator;

public class MasterClock_client {
    private static final long DEFAULT_DURATION_MS = 12000L;
    private static final long MIN_DURATION_MS = 6000L;
    private static final long MAX_DURATION_MS = 18000L;
    private static final float MIN_PHASE_LEAD_OFFSET = -0.45f;
    private static final float MAX_PHASE_LEAD_OFFSET = 0.45f;
    private static final float DEFAULT_PHASE_LEAD_OFFSET = 0.0f;

    // Допуск и пороги жёсткого демпфирования для гашения автоколебаний при смене периода
    private static final float MIN_CORRECTION_DEADBAND = 0.005f;
    private static final float DEFAULT_CORRECTION_DEADBAND = 0.015f;
    private static final float LARGE_ERROR_THRESHOLD = 0.16f;
    private static final long MAX_PERIOD_STEP_MS = 250L;

    // Коэффициенты сглаживания тренда ошибки (CTd) и темпа периода (CTp)
    private static final float ERROR_TREND_ALPHA = 0.45f;
    private static final float TEMPO_ALPHA = 0.40f;
    private static final long PERIOD_CHANGE_THRESHOLD_MS = 150L;
    private static final float MIN_DT_SEC = 0.02f;
    private static final float MAX_DT_SEC = 5.0f;

    // Границы жёсткого коэффициента демпфирования (dampingGain)
    private static final float INITIAL_DAMPING_GAIN = 0.30f;
    private static final float MIN_DAMPING_GAIN = 0.06f;
    private static final float MAX_DAMPING_GAIN = 0.45f;

    private ValueAnimator clockAnimator;
    private boolean isRunning = false;
    private MasterClockListener listener;
    private float currentPhaseValue = 0f;

    // Упреждение фазы на клиенте (по умолчанию 0.0f)
    private float phaseLeadOffset = DEFAULT_PHASE_LEAD_OFFSET;

    // Текущая и целевая длительность цикла (мс)
    private long baseDurationMs = DEFAULT_DURATION_MS;
    private long targetDurationMs = DEFAULT_DURATION_MS;

    // Состояние оценки тренда ошибки (CTd, циклов/с) и темпа периода (CTp, мс/с)
    private boolean hasPrevSyncSample = false;
    private long prevSyncElapsedMs = 0L;
    private float prevPhaseDiff = 0f;
    private float errorTrendCyclesPerSec = 0f;

    private long prevTargetDurationMs = DEFAULT_DURATION_MS;
    private float periodTempoMsPerSec = 0f;
    private float dampingGain = INITIAL_DAMPING_GAIN;

    public interface MasterClockListener {
        void onTick(float phase);
    }

    public MasterClock_client(MasterClockListener listener) {
        this.listener = listener;
    }

    public void setListener(MasterClockListener listener) {
        this.listener = listener;
    }

    /**
     * Единый маппинг сырой фазы [0.0..1.0) в фазу анимации [0.0..1.0)
     * для соотношений вдох/выдох ("1/1" — 50/50, "1/2" — 1/3 вдох, 2/3 выдох).
     */
    public static float mapPhaseForRatio(float rawPhase, String breathRatio) {
        float p = wrapPhase01(rawPhase);
        if ("1/2".equals(breathRatio)) {
            float inhaleSplit = 1.0f / 3.0f;
            if (p < inhaleSplit) {
                return 0.5f * (p / inhaleSplit);
            } else {
                return 0.5f + 0.5f * ((p - inhaleSplit) / (1.0f - inhaleSplit));
            }
        }
        return p;
    }

    public void setPhaseLeadOffset(float offset) {
        if (Float.isNaN(offset) || Float.isInfinite(offset)) {
            return;
        }
        this.phaseLeadOffset = Math.max(MIN_PHASE_LEAD_OFFSET, Math.min(MAX_PHASE_LEAD_OFFSET, offset));
    }

    public float getPhaseLeadOffset() {
        return phaseLeadOffset;
    }

    public void setBaseDurationMs(long durationMs) {
        long clamped = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, durationMs));
        long nowMs = SystemClock.elapsedRealtime();

        if (hasPrevSyncSample && nowMs > prevSyncElapsedMs) {
            float dtSec = (nowMs - prevSyncElapsedMs) / 1000.0f;
            if (dtSec >= MIN_DT_SEC && dtSec <= MAX_DT_SEC) {
                float instantTempo = (clamped - prevTargetDurationMs) / dtSec;
                periodTempoMsPerSec = TEMPO_ALPHA * instantTempo + (1.0f - TEMPO_ALPHA) * periodTempoMsPerSec;
            }
        }

        long periodDelta = Math.abs(clamped - this.targetDurationMs);
        this.prevTargetDurationMs = this.targetDurationMs;
        this.targetDurationMs = clamped;

        if (!isRunning || clockAnimator == null || !clockAnimator.isRunning()) {
            this.baseDurationMs = clamped;
            this.dampingGain = INITIAL_DAMPING_GAIN;
        } else if (periodDelta >= PERIOD_CHANGE_THRESHOLD_MS) {
            // При смене периода жёстко гасим импульс коррекции, чтобы не раскачивать маятник
            this.dampingGain = Math.max(MIN_DAMPING_GAIN, this.dampingGain * 0.25f);
            this.errorTrendCyclesPerSec = 0f;
        }
    }

    public long getBaseDurationMs() {
        return baseDurationMs;
    }

    public long getTargetDurationMs() {
        return targetDurationMs;
    }

    public float getErrorTrendCyclesPerSec() {
        return errorTrendCyclesPerSec;
    }

    public float getPeriodTempoMsPerSec() {
        return periodTempoMsPerSec;
    }

    public void start(float initialPhase) {
        if (isRunning) {
            adjustPhase(initialPhase);
            return;
        }
        isRunning = true;
        resetDynamicsState();

        float normalizedPhase = wrapPhase01(initialPhase);
        currentPhaseValue = normalizedPhase;
        baseDurationMs = targetDurationMs;

        createAndStartAnimator(normalizedPhase, baseDurationMs);
        if (listener != null) {
            listener.onTick(currentPhaseValue);
        }
    }

    private void createAndStartAnimator(float startPhase, long durationMs) {
        if (clockAnimator != null) {
            clockAnimator.cancel();
            clockAnimator = null;
        }

        float safeStart = wrapPhase01(startPhase);
        long safeDuration = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, durationMs));

        ValueAnimator animator = ValueAnimator.ofFloat(safeStart, safeStart + 1.0f);
        animator.setDuration(safeDuration);
        animator.setInterpolator(new LinearInterpolator());
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.addUpdateListener(animation -> {
            if (!isRunning) {
                return;
            }
            Object rawValue = animation.getAnimatedValue();
            if (!(rawValue instanceof Float)) {
                return;
            }
            float val = (Float) rawValue;
            currentPhaseValue = wrapPhase01(val);

            // Плавное сближение baseDurationMs с targetDurationMs на границах цикла без ошибок float -> long
            if (baseDurationMs != targetDurationMs && (currentPhaseValue < 0.05f || currentPhaseValue > 0.95f)) {
                long diff = targetDurationMs - baseDurationMs;
                long absStep = Math.min(Math.abs(diff), MAX_PERIOD_STEP_MS);
                long step = (diff < 0L) ? -absStep : absStep;
                baseDurationMs = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, baseDurationMs + step));
            }

            if (listener != null) {
                listener.onTick(currentPhaseValue);
            }
        });
        clockAnimator = animator;
        animator.start();
    }

    /**
     * Жёстко демпфированная фазовая коррекция с допуском по умолчанию (0.015f).
     */
    public void adjustPhase(float targetPhase) {
        adjustPhaseIfNeeded(targetPhase, DEFAULT_CORRECTION_DEADBAND);
    }

    /**
     * Коррекция фазы с жёстким демпфированием по тренду ошибки (CTd) и темпу периода (CTp).
     */
    public void adjustPhaseIfNeeded(float targetPhase, float deadband) {
        if (!isRunning || clockAnimator == null || !clockAnimator.isRunning()) {
            return;
        }
        if (Float.isNaN(targetPhase) || Float.isInfinite(targetPhase)) {
            return;
        }

        long nowMs = SystemClock.elapsedRealtime();
        float normTarget = wrapPhase01(targetPhase + phaseLeadOffset);
        float diff = wrapSignedHalfFloat(normTarget - currentPhaseValue);
        float absDiff = Math.abs(diff);

        if (hasPrevSyncSample && nowMs > prevSyncElapsedMs) {
            float dtSec = (nowMs - prevSyncElapsedMs) / 1000.0f;
            if (dtSec >= MIN_DT_SEC && dtSec <= MAX_DT_SEC) {
                float instantTrend = (absDiff - Math.abs(prevPhaseDiff)) / dtSec;
                errorTrendCyclesPerSec = ERROR_TREND_ALPHA * instantTrend
                        + (1.0f - ERROR_TREND_ALPHA) * errorTrendCyclesPerSec;

                boolean signFlipped = (prevPhaseDiff * diff) < 0f;
                boolean errorShrinking = errorTrendCyclesPerSec < 0f;
                boolean tempoChangingFast = Math.abs(periodTempoMsPerSec) > 250.0f;

                if (signFlipped) {
                    // Жёсткое гашение при смене знака ошибки (анти-маятник)
                    dampingGain = MIN_DAMPING_GAIN;
                } else if (errorShrinking && !tempoChangingFast) {
                    // Ошибка уже уменьшается к нулю — жёстко притормаживаем воздействие
                    dampingGain = Math.max(MIN_DAMPING_GAIN, dampingGain * 0.45f);
                } else {
                    // Ошибка растёт или удерживается — плавно наращиваем усиление в безопасных пределах
                    dampingGain = Math.min(MAX_DAMPING_GAIN, dampingGain + 0.04f);
                }
            }
        }

        prevPhaseDiff = diff;
        prevSyncElapsedMs = nowMs;
        hasPrevSyncSample = true;

        float safeDeadband = Math.max(MIN_CORRECTION_DEADBAND, deadband);
        if (absDiff <= safeDeadband) {
            return;
        }

        // Жёстко демпфированное изменение длительности цикла без перерегулирования
        float effectiveDiff = Math.min(absDiff, LARGE_ERROR_THRESHOLD) * Math.signum(diff);
        float rateScale = 1.0f - (effectiveDiff * dampingGain);
        long adjustedDuration = (long) (baseDurationMs * rateScale);

        long minLimit = (long) (baseDurationMs * 0.75f);
        long maxLimit = (long) (baseDurationMs * 1.25f);
        if (adjustedDuration < minLimit) {
            adjustedDuration = minLimit;
        } else if (adjustedDuration > maxLimit) {
            adjustedDuration = maxLimit;
        }

        Object rawAnimated = clockAnimator.getAnimatedValue();
        float currentAnimatedValue = (rawAnimated instanceof Float) ? wrapPhase01((Float) rawAnimated) : currentPhaseValue;
        createAndStartAnimator(currentAnimatedValue, adjustedDuration);
    }

    private void resetDynamicsState() {
        hasPrevSyncSample = false;
        prevSyncElapsedMs = 0L;
        prevPhaseDiff = 0f;
        errorTrendCyclesPerSec = 0f;
        prevTargetDurationMs = targetDurationMs;
        periodTempoMsPerSec = 0f;
        dampingGain = INITIAL_DAMPING_GAIN;
    }

    public void stop() {
        isRunning = false;
        currentPhaseValue = 0f;
        resetDynamicsState();
        if (clockAnimator != null) {
            clockAnimator.cancel();
            clockAnimator = null;
        }
    }

    public boolean isRunning() {
        return isRunning;
    }

    public float getCurrentPhaseValue() {
        return currentPhaseValue;
    }

    private static float wrapPhase01(float rawPhase) {
        if (Float.isNaN(rawPhase) || Float.isInfinite(rawPhase)) {
            return 0f;
        }
        float p = rawPhase % 1.0f;
        if (p < 0f) {
            p += 1.0f;
        }
        return p >= 1.0f ? 0f : p;
    }

    private static float wrapSignedHalfFloat(float delta) {
        float d = (delta + 0.5f) % 1.0f;
        if (d < 0f) {
            d += 1.0f;
        }
        return d - 0.5f;
    }
}
