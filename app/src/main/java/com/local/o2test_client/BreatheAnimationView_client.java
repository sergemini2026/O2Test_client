package com.local.o2test_client;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

public class BreatheAnimationView_client extends View {
    private static final int BACKGROUND_COLOR = 0xFF1E222A;
    private static final int IDLE_INNER_COLOR = 0xFFFF2D55;
    private static final int IDLE_OUTER_COLOR = 0xDDFF2D55;
    private static final int ACTIVE_INNER_BASE = 0xFFFF2D55;
    private static final int ACTIVE_INNER_TARGET = 0xCCFF4081;
    private static final int ACTIVE_OUTER_BASE = 0xC8FF2D55;
    private static final int ACTIVE_OUTER_TARGET = 0x40FF4081;

    private static final int PETAL_COUNT = 6;
    private static final float BASE_CENTER = 100f;
    private static final float IDLE_RADIUS = 24f;
    private static final float MAX_ORBIT_DISTANCE = 28f;
    private static final float PETAL_RADIUS = 26f;
    private static final float MAX_ROTATION_DEG = 45.0f;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint petalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();

    private Shader idleShader;
    private float cachedWidth = -1f;
    private float cachedHeight = -1f;
    private float cachedCenterX = 0f;
    private float cachedCenterY = 0f;
    private float cachedRadius = 0f;

    private boolean isMonitoringActive = false;
    private float animationProgress = 0f; // [0.0 ... 1.0) для лепестков пейсера
    private String breathRatio = "1/1";     // "1/1" — 50/50 или "1/2" — 1/3 вдох / 2/3 выдох

    public BreatheAnimationView_client(Context context) {
        super(context);
        init();
    }

    public BreatheAnimationView_client(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        bgPaint.setColor(BACKGROUND_COLOR);
        bgPaint.setStyle(Paint.Style.FILL);
        petalPaint.setStyle(Paint.Style.FILL);

        idleShader = new RadialGradient(
                BASE_CENTER,
                BASE_CENTER,
                IDLE_RADIUS,
                new int[]{IDLE_INNER_COLOR, IDLE_OUTER_COLOR},
                new float[]{0.0f, 1.0f},
                Shader.TileMode.CLAMP
        );

        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        isMonitoringActive = false;
        animationProgress = 0f;
    }

    public void setBreathRatio(String ratio) {
        String normalized = normalizeRatio(ratio);
        if (!normalized.equals(this.breathRatio)) {
            this.breathRatio = normalized;
            invalidate();
        }
    }

    public String getBreathRatio() {
        return breathRatio;
    }

    private static String normalizeRatio(String ratio) {
        if (ratio != null && "1/2".equals(ratio.trim())) {
            return "1/2";
        }
        return "1/1";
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

    private static float mapPhaseForRatio(float rawPhase, String ratio) {
        float p = wrapPhase01(rawPhase);
        if ("1/2".equals(ratio)) {
            float inhaleSplit = 1.0f / 3.0f;
            if (p < inhaleSplit) {
                return 0.5f * (p / inhaleSplit);
            } else {
                return 0.5f + 0.5f * ((p - inhaleSplit) / (1.0f - inhaleSplit));
            }
        }
        return p;
    }

    public void startMonitoring() {
        isMonitoringActive = true;
        invalidate();
    }

    public void stopMonitoring() {
        isMonitoringActive = false;
        animationProgress = 0f;
        invalidate();
    }

    public void updatePhaseExternal(float phase) {
        if (!isMonitoringActive) {
            isMonitoringActive = true;
        }
        this.animationProgress = wrapPhase01(phase);
        invalidate();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) {
            stopMonitoring();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopMonitoring();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        int width = getMeasuredWidth();
        if (width > 0) {
            setMeasuredDimension(width, width);
        }
    }

    private void updateGeometryCacheIfNeeded(float width, float height) {
        if (Float.compare(width, cachedWidth) == 0 && Float.compare(height, cachedHeight) == 0) {
            return;
        }
        cachedWidth = width;
        cachedHeight = height;
        cachedCenterX = width / 2f;
        cachedCenterY = height / 2f;
        cachedRadius = Math.min(width, height) / 2f;

        clipPath.reset();
        clipPath.addCircle(cachedCenterX, cachedCenterY, cachedRadius, Path.Direction.CW);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float width = getWidth();
        float height = getHeight();
        if (width <= 0f || height <= 0f) {
            return;
        }

        updateGeometryCacheIfNeeded(width, height);

        // 1. Анимированный фрактальный пейсер внутри круга
        canvas.save(); // [1] clipPath
        canvas.clipPath(clipPath);
        canvas.drawCircle(cachedCenterX, cachedCenterY, cachedRadius, bgPaint);

        float scale = cachedRadius / BASE_CENTER;
        float dx = cachedCenterX - BASE_CENTER * scale;
        float dy = cachedCenterY - BASE_CENTER * scale;

        canvas.save(); // [2] translate/scale
        canvas.translate(dx, dy);
        canvas.scale(scale, scale);

        if (!isMonitoringActive) {
            petalPaint.setShader(idleShader);
            canvas.drawCircle(BASE_CENTER, BASE_CENTER, IDLE_RADIUS, petalPaint);

            canvas.restore(); // снимаем [2] translate/scale
            canvas.restore(); // снимаем [1] clipPath
            return;
        }

        float mappedProgress = mapPhaseForRatio(animationProgress, breathRatio);

        float breathPhase;
        if (mappedProgress <= 0.5f) {
            float t = mappedProgress * 2.0f;
            breathPhase = (float) (1.0 - Math.cos(t * Math.PI)) / 2f;
        } else {
            float t = (mappedProgress - 0.5f) * 2.0f;
            breathPhase = (float) (1.0 + Math.cos(t * Math.PI)) / 2f;
        }

        float activeRotation = (float) (Math.sin(mappedProgress * 2.0 * Math.PI) * MAX_ROTATION_DEG);

        canvas.save(); // [3] rotate
        canvas.rotate(activeRotation, BASE_CENTER, BASE_CENTER);

        int innerColor = interpolateColor(ACTIVE_INNER_BASE, ACTIVE_INNER_TARGET, breathPhase);
        int outerColor = interpolateColor(ACTIVE_OUTER_BASE, ACTIVE_OUTER_TARGET, breathPhase);
        int[] gradientColors = new int[]{innerColor, outerColor};
        float[] gradientStops = new float[]{0.0f, 1.0f};

        float orbitDistance = MAX_ORBIT_DISTANCE * breathPhase;

        for (int i = 0; i < PETAL_COUNT; i++) {
            double angle = i * (2.0 * Math.PI / PETAL_COUNT);
            float cx = BASE_CENTER + (float) (orbitDistance * Math.cos(angle));
            float cy = BASE_CENTER + (float) (orbitDistance * Math.sin(angle));

            petalPaint.setShader(new RadialGradient(
                    cx,
                    cy,
                    PETAL_RADIUS,
                    gradientColors,
                    gradientStops,
                    Shader.TileMode.CLAMP
            ));
            canvas.drawCircle(cx, cy, PETAL_RADIUS, petalPaint);
        }

        petalPaint.setShader(new RadialGradient(
                BASE_CENTER,
                BASE_CENTER,
                PETAL_RADIUS,
                gradientColors,
                gradientStops,
                Shader.TileMode.CLAMP
        ));
        canvas.drawCircle(BASE_CENTER, BASE_CENTER, PETAL_RADIUS, petalPaint);

        canvas.restore(); // снимаем [3] rotate
        canvas.restore(); // снимаем [2] translate/scale
        canvas.restore(); // снимаем [1] clipPath
    }

    private static int interpolateColor(int colorA, int colorB, float fraction) {
        float clamped = Math.max(0f, Math.min(1f, fraction));
        int a = (int) (Color.alpha(colorA) + clamped * (Color.alpha(colorB) - Color.alpha(colorA)));
        int r = (int) (Color.red(colorA) + clamped * (Color.red(colorB) - Color.red(colorA)));
        int g = (int) (Color.green(colorA) + clamped * (Color.green(colorB) - Color.green(colorA)));
        int b = (int) (Color.blue(colorA) + clamped * (Color.blue(colorB) - Color.blue(colorA)));
        return Color.argb(a, r, g, b);
    }
}
