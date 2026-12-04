package com.local.o2test_client;

import android.animation.ValueAnimator;
import android.view.animation.LinearInterpolator;

public class MasterClock_client {
    private static final long DEFAULT_DURATION_MS = 12000L;
    private static final long MIN_DURATION_MS = 6000L;
    private static final long MAX_DURATION_MS = 18000L;
    private static final float MIN_PHASE_LEAD_OFFSET = -0.45f;
    private static final float MAX_PHASE_LEAD_OFFSET = 0.45f;
    private static final float DEFAULT_PHASE_LEAD_OFFSET = 0.0f;

    // Минимальный допуск рассогласования фазы [0..0.5] для первого этапа (быстрое попадание в фазу)
    private static final float MIN_CORRECTION_DEADBAND = 0.005f;
    private static final float DEFAULT_CORRECTION_DEADBAND = 0.005f;
    // Порог крупного рассогласования для мгновенного захвата фазы на первом этапе
    private static final float SNAP_THRESHOLD = 0.08f;
    private static final long MAX_PERIOD_STEP_MS = 500L;

    private ValueAnimator clockAnimator;
    private boolean isRunning = false;
    private MasterClockListener listener;
    private float currentPhaseValue = 0f;

    // Упреждение на клиенте отключено (0.0f)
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
        long clamped = Math.max(MIN_DURATION_MS, Math.min(MAX_DURATION_MS, durationMs));
        this.targetDurationMs = clamped;
        if (!isRunning || clockAnimator == null || !clockAnimator.isRunning()) {
            this.baseDurationMs = clamped;
        } else if (this.baseDurationMs != clamped) {
            this.baseDurationMs = clamped;
            float currentAnimatedValue = getCurrentAnimatedPhase();
            createAndStartAnimator(currentAnimatedValue, this.baseDurationMs);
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
            setPhaseDirect(initialPhase);
            return;
        }
        isRunning = true;

        float normalizedPhase = wrapPhase01(initialPhase);
        currentPhaseValue = normalizedPhase;
        baseDurationMs = targetDurationMs;

        createAndStartAnimator(normalizedPhase, baseDurationMs);
        if (listener != null) {
            listener.onTick(currentPhaseValue);
        }
    }

    /**
     * Прямая установка фазы с перезапуском цикла от указанной точки без задержки.
     */
    public void setPhaseDirect(float phase) {
        if (Float.isNaN(phase) || Float.isInfinite(phase)) {
            return;
        }
        float normalizedPhase = wrapPhase01(phase);
        currentPhaseValue = normalizedPhase;
        if (!isRunning) {
            return;
        }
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
     * Подстройка фазы с минимальным допуском (0.005f) и быстрым захватом при крупном расхождении.
     */
    public void adjustPhase(float targetPhase) {
        adjustPhaseIfNeeded(targetPhase, DEFAULT_CORRECTION_DEADBAND);
    }

    /**
     * Коррекция фазы с учётом порога допуска и быстрого попадания в фазу на первом этапе.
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
        float absDiff = Math.abs(diff);
        if (absDiff <= safeDeadband) {
            return;
        }

        // На первом этапе при заметном расхождении захватываем фазу напрямую, чтобы быстро встать в такт
        if (absDiff >= SNAP_THRESHOLD) {
            setPhaseDirect(normTarget);
            return;
        }

        long adjustedDuration = (long) (baseDurationMs * (1.0f - (diff * 0.7f)));
        long minLimit = (long) (baseDurationMs * 0.70f);
        long maxLimit = (long) (baseDurationMs * 1.30f);
        if (adjustedDuration < minLimit) {
            adjustedDuration = minLimit;
        } else if (adjustedDuration > maxLimit) {
            adjustedDuration = maxLimit;
        }

        float currentAnimatedValue = getCurrentAnimatedPhase();
        createAndStartAnimator(currentAnimatedValue, adjustedDuration);
    }

    private float getCurrentAnimatedPhase() {
        if (clockAnimator != null) {
            Object rawAnimated = clockAnimator.getAnimatedValue();
            if (rawAnimated instanceof Float) {
                return wrapPhase01((Float) rawAnimated);
            }
        }
        return currentPhaseValue;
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
