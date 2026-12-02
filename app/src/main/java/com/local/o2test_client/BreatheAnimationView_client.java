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
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint petalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();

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
        bgPaint.setColor(0xFF1E222A);
        bgPaint.setStyle(Paint.Style.FILL);

        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        isMonitoringActive = false;
        animationProgress = 0f;
    }

    public void setBreathRatio(String ratio) {
        String normalized = ("1/2".equals(ratio != null ? ratio.trim() : "")) ? "1/2" : "1/1";
        if (!normalized.equals(this.breathRatio)) {
            this.breathRatio = normalized;
            invalidate();
        }
    }

    public String getBreathRatio() {
        return breathRatio;
    }

    private static float mapPhaseForRatio(float rawPhase, String ratio) {
        float p = rawPhase % 1.0f;
        if (p < 0f) {
            p += 1.0f;
        }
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
        float normalized = phase % 1.0f;
        if (normalized < 0f) {
            normalized += 1.0f;
        }
        this.animationProgress = normalized;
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

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float width = getWidth();
        float height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        float centerX = width / 2f;
        float centerY = height / 2f;
        float radius = Math.min(width, height) / 2f;

        // 1. Анимированный фрактальный пейсер внутри круга
        clipPath.reset();
        clipPath.addCircle(centerX, centerY, radius, Path.Direction.CW);

        canvas.save(); // [1] сохраняем состояние до clipPath
        canvas.clipPath(clipPath);

        canvas.drawCircle(centerX, centerY, radius, bgPaint);

        float scale = radius / 100f;
        float dx = centerX - 100f * scale;
        float dy = centerY - 100f * scale;

        canvas.save(); // [2] сохраняем состояние до translate/scale
        canvas.translate(dx, dy);
        canvas.scale(scale, scale);

        if (!isMonitoringActive) {
            petalPaint.setShader(new RadialGradient(100f, 100f, 24f,
                    new int[]{0xFFFF2D55, 0xDDFF2D55}, new float[]{0.0f, 1.0f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(100f, 100f, 24f, petalPaint);

            canvas.restore(); // снимаем [2] translate/scale
            canvas.restore(); // снимаем [1] clipPath
        } else {
            float mappedProgress = mapPhaseForRatio(animationProgress, breathRatio);

            float breathPhase;
            if (mappedProgress <= 0.5f) {
                float t = mappedProgress * 2.0f;
                breathPhase = (float) (1.0 - Math.cos(t * Math.PI)) / 2f;
            } else {
                float t = (mappedProgress - 0.5f) * 2.0f;
                breathPhase = (float) (1.0 + Math.cos(t * Math.PI)) / 2f;
            }

            float activeRotation = (float) (Math.sin(mappedProgress * 2.0 * Math.PI) * 45.0f);

            canvas.save(); // [3] сохраняем состояние до rotate
            canvas.rotate(activeRotation, 100f, 100f);

            int innerColor = interpolateColor(0xFFFF2D55, 0xCCFF4081, breathPhase);
            int outerColor = interpolateColor(0xC8FF2D55, 0x40FF4081, breathPhase);

            int petalCount = 6;
            float orbitDistance = 28f * breathPhase;
            float petalRadius = 26f;

            for (int i = 0; i < petalCount; i++) {
                double angle = i * (2.0 * Math.PI / petalCount);
                float cx = 100f + (float) (orbitDistance * Math.cos(angle));
                float cy = 100f + (float) (orbitDistance * Math.sin(angle));

                petalPaint.setShader(new RadialGradient(cx, cy, petalRadius,
                        new int[]{innerColor, outerColor}, new float[]{0.0f, 1.0f}, Shader.TileMode.CLAMP));
                canvas.drawCircle(cx, cy, petalRadius, petalPaint);
            }

            petalPaint.setShader(new RadialGradient(100f, 100f, petalRadius,
                    new int[]{innerColor, outerColor}, new float[]{0.0f, 1.0f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(100f, 100f, petalRadius, petalPaint);

            canvas.restore(); // снимаем [3] rotate
            canvas.restore(); // снимаем [2] translate/scale
            canvas.restore(); // снимаем [1] clipPath
        }
    }

    private int interpolateColor(int colorA, int colorB, float fraction) {
        int a = (int) (Color.alpha(colorA) + fraction * (Color.alpha(colorB) - Color.alpha(colorA)));
        int r = (int) (Color.red(colorA) + fraction * (Color.red(colorB) - Color.red(colorA)));
        int g = (int) (Color.green(colorA) + fraction * (Color.green(colorB) - Color.green(colorA)));
        int b = (int) (Color.blue(colorA) + fraction * (Color.blue(colorB) - Color.blue(colorA)));
        return Color.argb(a, r, g, b);
    }
}
