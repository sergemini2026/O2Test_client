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
    private static final float VIRTUAL_CENTER = 100f;
    private static final float IDLE_RADIUS = 24f;
    private static final int PETAL_COUNT = 6;
    private static final float MAX_ORBIT_DISTANCE = 28f;
    private static final float PETAL_RADIUS = 26f;
    private static final float MAX_ROTATION_DEG = 45f;

    private static final int IDLE_INNER_COLOR = 0xFFFF2D55;
    private static final int IDLE_OUTER_COLOR = 0xDDFF2D55;
    private static final int ACTIVE_INNER_START = 0xFFFF2D55;
    private static final int ACTIVE_INNER_END = 0xCCFF4081;
    private static final int ACTIVE_OUTER_START = 0xC8FF2D55;
    private static final int ACTIVE_OUTER_END = 0x40FF4081;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint petalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();

    private final float[] idleStops = new float[]{0.0f, 1.0f};
    private final int[] idleColors = new int[]{IDLE_INNER_COLOR, IDLE_OUTER_COLOR};
    private final float[] petalStops = new float[]{0.0f, 1.0f};
    private final int[] petalColors = new int[2];

    private boolean isMonitoringActive = false;
    private float animationProgress = 0f; // [0.0 ... 1.0) для лепестков пейсера
    private String breathRatio = "1/1";     // "1/1" — 50/50 или "1/2" — 1/3 вдох / 2/3 выдох

    // Кэш геометрии и шейдеров
    private int cachedWidth = -1;
    private int cachedHeight = -1;
    private float cachedCenterX = 0f;
    private float cachedCenterY = 0f;
    private float cachedRadius = 0f;
    private float cachedScale = 1f;
    private float cachedDx = 0f;
    private float cachedDy = 0f;

    private Shader cachedIdleShader = null;
    private boolean cachedIdleShaderValid = false;

    private final Shader[] cachedPetalShaders = new Shader[PETAL_COUNT];
    private Shader cachedCenterPetalShader = null;
    private int cachedInnerColor = 0;
    private int cachedOuterColor = 0;
    private float cachedOrbitDistance = Float.NaN;
    private boolean cachedActiveShadersValid = false;

    public BreatheAnimationView_client(Context context) {
        super(context);
        init();
    }

    public BreatheAnimationView_client(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        bgPaint.setColor(0xFF1E222A);
        bgPaint.setStyle(Paint.Style.FILL);
        petalPaint.setStyle(Paint.Style.FILL);

        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        isMonitoringActive = false;
        animationProgress = 0f;
        invalidateShaderCache();
    }

    public void setBreathRatio(String ratio) {
        String normalized = ("1/2".equals(ratio != null ? ratio.trim() : "")) ? "1/2" : "1/1";
        if (!normalized.equals(this.breathRatio)) {
            this.breathRatio = normalized;
            cachedActiveShadersValid = false;
            invalidate();
        }
    }

    public String getBreathRatio() {
        return breathRatio;
    }

    private static float wrap01(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return 0f;
        }
        float p = value % 1.0f;
        if (p < 0f) {
            p += 1.0f;
        }
        return p >= 1.0f ? 0f : p;
    }

    private static float clamp01(float value) {
        if (value < 0f) return 0f;
        if (value > 1f) return 1f;
        return value;
    }

    private static float mapPhaseForRatio(float rawPhase, String ratio) {
        float p = wrap01(rawPhase);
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
        boolean stateChanged = !isMonitoringActive;
        isMonitoringActive = true;
        if (stateChanged) {
            cachedActiveShadersValid = false;
        }
        invalidate();
    }

    public void stopMonitoring() {
        boolean stateChanged = isMonitoringActive || animationProgress != 0f;
        isMonitoringActive = false;
        animationProgress = 0f;
        if (stateChanged) {
            cachedActiveShadersValid = false;
        }
        invalidate();
    }

    public void updatePhaseExternal(float phase) {
        if (!isMonitoringActive) {
            isMonitoringActive = true;
            cachedActiveShadersValid = false;
        }
        float normalized = wrap01(phase);
        if (Math.abs(normalized - this.animationProgress) > 1e-6f) {
            this.animationProgress = normalized;
            invalidate();
        }
    }

    private void invalidateShaderCache() {
        cachedIdleShader = null;
        cachedIdleShaderValid = false;
        cachedCenterPetalShader = null;
        cachedOrbitDistance = Float.NaN;
        cachedActiveShadersValid = false;
        for (int i = 0; i < PETAL_COUNT; i++) {
            cachedPetalShaders[i] = null;
        }
    }

    private void ensureGeometryCache(int width, int height) {
        if (width == cachedWidth && height == cachedHeight && cachedRadius > 0f) {
            return;
        }
        cachedWidth = width;
        cachedHeight = height;
        cachedCenterX = width / 2f;
        cachedCenterY = height / 2f;
        cachedRadius = Math.min(width, height) / 2f;
        cachedScale = cachedRadius / VIRTUAL_CENTER;
        cachedDx = cachedCenterX - VIRTUAL_CENTER * cachedScale;
        cachedDy = cachedCenterY - VIRTUAL_CENTER * cachedScale;

        clipPath.reset();
        clipPath.addCircle(cachedCenterX, cachedCenterY, cachedRadius, Path.Direction.CW);

        invalidateShaderCache();
    }

    private Shader getOrCreateIdleShader() {
        if (!cachedIdleShaderValid || cachedIdleShader == null) {
            cachedIdleShader = new RadialGradient(
                    VIRTUAL_CENTER,
                    VIRTUAL_CENTER,
                    IDLE_RADIUS,
                    idleColors,
                    idleStops,
                    Shader.TileMode.CLAMP
            );
            cachedIdleShaderValid = true;
        }
        return cachedIdleShader;
    }

    private void ensureActiveShaders(int innerColor, int outerColor, float orbitDistance) {
        boolean colorsUnchanged = cachedActiveShadersValid
                && innerColor == cachedInnerColor
                && outerColor == cachedOuterColor;
        boolean orbitUnchanged = cachedActiveShadersValid
                && !Float.isNaN(cachedOrbitDistance)
                && Math.abs(orbitDistance - cachedOrbitDistance) < 1e-4f;

        if (colorsUnchanged && orbitUnchanged && cachedCenterPetalShader != null) {
            return;
        }

        if (!colorsUnchanged || cachedCenterPetalShader == null) {
            petalColors[0] = innerColor;
            petalColors[1] = outerColor;
            cachedCenterPetalShader = new RadialGradient(
                    VIRTUAL_CENTER,
                    VIRTUAL_CENTER,
                    PETAL_RADIUS,
                    petalColors,
                    petalStops,
                    Shader.TileMode.CLAMP
            );
        }

        if (!colorsUnchanged || !orbitUnchanged) {
            petalColors[0] = innerColor;
            petalColors[1] = outerColor;
            for (int i = 0; i < PETAL_COUNT; i++) {
                double angle = i * (2.0 * Math.PI / PETAL_COUNT);
                float cx = VIRTUAL_CENTER + (float) (orbitDistance * Math.cos(angle));
                float cy = VIRTUAL_CENTER + (float) (orbitDistance * Math.sin(angle));
                cachedPetalShaders[i] = new RadialGradient(
                        cx,
                        cy,
                        PETAL_RADIUS,
                        petalColors,
                        petalStops,
                        Shader.TileMode.CLAMP
                );
            }
        }

        cachedInnerColor = innerColor;
        cachedOuterColor = outerColor;
        cachedOrbitDistance = orbitDistance;
        cachedActiveShadersValid = true;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) {
            ensureGeometryCache(w, h);
        }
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
        invalidateShaderCache();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int widthMode = MeasureSpec.getMode(widthMeasureSpec);
        int heightMode = MeasureSpec.getMode(heightMeasureSpec);
        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        int heightSize = MeasureSpec.getSize(heightMeasureSpec);

        int size;
        if (widthMode != MeasureSpec.UNSPECIFIED && heightMode != MeasureSpec.UNSPECIFIED) {
            size = Math.min(widthSize, heightSize);
        } else if (widthMode != MeasureSpec.UNSPECIFIED) {
            size = widthSize;
        } else if (heightMode != MeasureSpec.UNSPECIFIED) {
            size = heightSize;
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            size = Math.max(getMeasuredWidth(), getMeasuredHeight());
        }

        if (size < 0) {
            size = 0;
        }
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        ensureGeometryCache(width, height);

        // 1. Анимированный фрактальный пейсер внутри круга
        canvas.save(); // [1] сохраняем состояние до clipPath
        canvas.clipPath(clipPath);

        canvas.drawCircle(cachedCenterX, cachedCenterY, cachedRadius, bgPaint);

        canvas.save(); // [2] сохраняем состояние до translate/scale
        canvas.translate(cachedDx, cachedDy);
        canvas.scale(cachedScale, cachedScale);

        if (!isMonitoringActive) {
            petalPaint.setShader(getOrCreateIdleShader());
            canvas.drawCircle(VIRTUAL_CENTER, VIRTUAL_CENTER, IDLE_RADIUS, petalPaint);

            canvas.restore(); // снимаем [2] translate/scale
            canvas.restore(); // снимаем [1] clipPath
        } else {
            float mappedProgress = mapPhaseForRatio(animationProgress, breathRatio);

            float breathPhase;
            if (mappedProgress <= 0.5f) {
                float t = clamp01(mappedProgress * 2.0f);
                breathPhase = (float) ((1.0 - Math.cos(t * Math.PI)) * 0.5);
            } else {
                float t = clamp01((mappedProgress - 0.5f) * 2.0f);
                breathPhase = (float) ((1.0 + Math.cos(t * Math.PI)) * 0.5);
            }
            breathPhase = clamp01(breathPhase);

            float activeRotation = (float) (Math.sin(mappedProgress * 2.0 * Math.PI) * MAX_ROTATION_DEG);

            int innerColor = interpolateColor(ACTIVE_INNER_START, ACTIVE_INNER_END, breathPhase);
            int outerColor = interpolateColor(ACTIVE_OUTER_START, ACTIVE_OUTER_END, breathPhase);
            float orbitDistance = MAX_ORBIT_DISTANCE * breathPhase;

            ensureActiveShaders(innerColor, outerColor, orbitDistance);

            canvas.save(); // [3] сохраняем состояние до rotate
            canvas.rotate(activeRotation, VIRTUAL_CENTER, VIRTUAL_CENTER);

            for (int i = 0; i < PETAL_COUNT; i++) {
                double angle = i * (2.0 * Math.PI / PETAL_COUNT);
                float cx = VIRTUAL_CENTER + (float) (orbitDistance * Math.cos(angle));
                float cy = VIRTUAL_CENTER + (float) (orbitDistance * Math.sin(angle));

                petalPaint.setShader(cachedPetalShaders[i]);
                canvas.drawCircle(cx, cy, PETAL_RADIUS, petalPaint);
            }

            petalPaint.setShader(cachedCenterPetalShader);
            canvas.drawCircle(VIRTUAL_CENTER, VIRTUAL_CENTER, PETAL_RADIUS, petalPaint);

            canvas.restore(); // снимаем [3] rotate
            canvas.restore(); // снимаем [2] translate/scale
            canvas.restore(); // снимаем [1] clipPath
        }
    }

    private static int interpolateColor(int colorA, int colorB, float fraction) {
        float t = clamp01(fraction);
        int a = Math.round(Color.alpha(colorA) + t * (Color.alpha(colorB) - Color.alpha(colorA)));
        int r = Math.round(Color.red(colorA) + t * (Color.red(colorB) - Color.red(colorA)));
        int g = Math.round(Color.green(colorA) + t * (Color.green(colorB) - Color.green(colorA)));
        int b = Math.round(Color.blue(colorA) + t * (Color.blue(colorB) - Color.blue(colorA)));
        return Color.argb(a, r, g, b);
    }
}
