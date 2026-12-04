package com.local.o2test_client;

import android.animation.ValueAnimator;
import android.view.animation.LinearInterpolator;

public class MasterClock_client {
    private static final long DEFAULT_DURATION_MS = 12000L;
    private static final long MIN_DURATION_MS = 6000L;
    private static final long MAX_DURATION_MS = 18000L;
    private static final float MIN_PHASE_LEAD_OFFSET = -0.45f;
    private static final float MAX_PHASE_LEAD_OFFSET = 0.45f;
    private static final float DEFAULT_PHASE_LEAD_OFFSET = 0.30f;

    // Допуск циклического рассогласования фазы [0..0.5], ниже которого перезапуск ValueAnimator не требуется
    private static final float DEFAULT_CORRECTION_DEADBAND = 0.025f;
    private static final float MIN_CORRECTION_DEADBAND = 0.005f;
    private static final long MAX_PERIOD_STEP_MS = 250L;

    private ValueAnimator clockAnimator;
    private boolean isRunning = false;
    private MasterClockListener listener;
    private float currentPhaseValue = 0f;

    // Упреждение фазы синхронизировано с мастером (+0.30f цикла)
    private float phaseLeadOffset = DEFAULT_PHASE_LEAD_OFFSET;

    // Базовая длительность текущего цикла и целевая длительность (мс), задаваемая из periodSec * 1000L
    private long baseDurationMs = DEFAULT_DURATION_MS;
    private long targetDurationMs = DEFAULT_DURATION_MS;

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
        this.targetDurationMs = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, durationMs));
        if (!isRunning || clockAnimator == null || !clockAnimator.isRunning()) {
            this.baseDurationMs = this.targetDurationMs;
        }
    }

    public long getBaseDurationMs() {
        return baseDurationMs;
    }

    public long getTargetDurationMs() {
        return targetDurationMs;
    }

    public void start(float initialPhase) {
        if (isRunning) {
            return;
        }
        isRunning = true;

        float normalizedPhase = wrapPhase01(initialPhase);
        currentPhaseValue = normalizedPhase;
        baseDurationMs = targetDurationMs;

        createAndStartAnimator(normalizedPhase, baseDurationMs);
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

            // Плавное приближение baseDurationMs к targetDurationMs на границах цикла без резких рывков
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
     * Мягкая фазовая автокоррекция с допуском по умолчанию (0.025f) без частых перезапусков аниматора.
     */
    public void adjustPhase(float targetPhase) {
        adjustPhaseIfNeeded(targetPhase, DEFAULT_CORRECTION_DEADBAND);
    }

    /**
     * Сверхмягкая фазовая автокоррекция с учётом упреждения фазы и порога допуска:
     * перезапускает аниматор с плавно скорректированной длительностью только при выходе за deadband.
     */
    public void adjustPhaseIfNeeded(float targetPhase, float deadband) {
        if (!isRunning || clockAnimator == null || !clockAnimator.isRunning()) {
            return;
        }
        if (Float.isNaN(targetPhase) || Float.isInfinite(targetPhase)) {
            return;
        }

        float normTarget = wrapPhase01(targetPhase + phaseLeadOffset);
        float diff = normTarget - currentPhaseValue;
        if (diff > 0.5f) {
            diff -= 1.0f;
        } else if (diff < -0.5f) {
            diff += 1.0f;
        }

        float safeDeadband = Math.max(MIN_CORRECTION_DEADBAND, deadband);
        if (Math.abs(diff) <= safeDeadband) {
            return;
        }

        long adjustedDuration = (long) (baseDurationMs * (1.0f - (diff * 0.4f)));
        long minLimit = (long) (baseDurationMs * 0.85f);
        long maxLimit = (long) (baseDurationMs * 1.15f);
        if (adjustedDuration < minLimit) {
            adjustedDuration = minLimit;
        } else if (adjustedDuration > maxLimit) {
            adjustedDuration = maxLimit;
        }

        Object rawAnimated = clockAnimator.getAnimatedValue();
        float currentAnimatedValue = (rawAnimated instanceof Float) ? (Float) rawAnimated : currentPhaseValue;
        createAndStartAnimator(currentAnimatedValue, adjustedDuration);
    }

    public void stop() {
        isRunning = false;
        currentPhaseValue = 0f;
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
}
