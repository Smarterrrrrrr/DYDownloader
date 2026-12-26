package com.hhst.dydownloader;

import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;
import androidx.annotation.Nullable;
import com.google.android.material.color.MaterialColors;

/**
 * Circular bubble content whose fill level rises like water from bottom to top to show download
 * progress. The wave animates while a download is in flight.
 */
public class WaterFillView extends View {

  public interface Listener {
    void onLevelChanged(float level);
  }

  private static final float WAVE_AMPLITUDE_RATIO = 0.035f;
  private static final long WAVE_DURATION_MS = 1500L;
  private static final long LEVEL_DURATION_MS = 420L;

  private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint waterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint backWaterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path clipPath = new Path();
  private final Path wavePath = new Path();

  private float level;
  private float phase;
  private ValueAnimator levelAnimator;
  private ValueAnimator waveAnimator;
  @Nullable private Listener listener;

  public WaterFillView(Context context) {
    this(context, null);
  }

  public WaterFillView(Context context, @Nullable AttributeSet attrs) {
    super(context, attrs);
    basePaint.setStyle(Paint.Style.FILL);
    basePaint.setColor(
        MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer));
    int waterColor =
        MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary);
    waterPaint.setStyle(Paint.Style.FILL);
    waterPaint.setColor(waterColor);
    backWaterPaint.setStyle(Paint.Style.FILL);
    backWaterPaint.setColor(withAlpha(waterColor, 0x59));
  }

  public void setListener(@Nullable Listener listener) {
    this.listener = listener;
  }

  /** Animates the water to the given 0..100 progress. */
  public void setProgress(int percent) {
    int clamped = Math.max(0, Math.min(100, percent));
    animateLevelTo(clamped / 100f);
  }

  /** Smoothly drains the water back to empty. */
  public void reset() {
    animateLevelTo(0f);
  }

  /** Drops the water immediately, without animation. */
  public void resetImmediate() {
    cancelLevelAnimator();
    level = 0f;
    stopWave();
    notifyLevel();
    invalidate();
  }

  @Override
  protected void onDetachedFromWindow() {
    cancelLevelAnimator();
    stopWave();
    super.onDetachedFromWindow();
  }

  private void animateLevelTo(float target) {
    boolean running = levelAnimator != null && levelAnimator.isRunning();
    if (Math.abs(target - level) < 0.001f && !running) {
      level = target;
      if (target <= 0f || target >= 1f) {
        stopWave();
      }
      notifyLevel();
      invalidate();
      return;
    }
    if (target > 0f && level < 1f) {
      startWave();
    }
    cancelLevelAnimator();
    levelAnimator = ValueAnimator.ofFloat(level, target);
    levelAnimator.setDuration(LEVEL_DURATION_MS);
    levelAnimator.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
    levelAnimator.addUpdateListener(
        animator -> {
          level = (float) animator.getAnimatedValue();
          notifyLevel();
          invalidate();
        });
    levelAnimator.addListener(
        new AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(android.animation.Animator animation) {
            if (target <= 0f || target >= 1f) {
              stopWave();
            }
          }
        });
    levelAnimator.start();
  }

  private void cancelLevelAnimator() {
    if (levelAnimator != null) {
      levelAnimator.cancel();
      levelAnimator = null;
    }
  }

  private void startWave() {
    if (waveAnimator != null && waveAnimator.isRunning()) {
      return;
    }
    waveAnimator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2));
    waveAnimator.setDuration(WAVE_DURATION_MS);
    waveAnimator.setRepeatCount(ValueAnimator.INFINITE);
    waveAnimator.setInterpolator(new LinearInterpolator());
    waveAnimator.addUpdateListener(
        animator -> {
          phase = (float) animator.getAnimatedValue();
          invalidate();
        });
    waveAnimator.start();
  }

  private void stopWave() {
    if (waveAnimator != null) {
      waveAnimator.cancel();
      waveAnimator = null;
    }
  }

  private void notifyLevel() {
    if (listener != null) {
      listener.onLevelChanged(level);
    }
  }

  @Override
  protected void onDraw(Canvas canvas) {
    float width = getWidth();
    float height = getHeight();
    if (width <= 0f || height <= 0f) {
      return;
    }
    float radius = Math.min(width, height) / 2f;
    float centerX = width / 2f;
    float centerY = height / 2f;
    canvas.drawCircle(centerX, centerY, radius, basePaint);
    if (level <= 0.001f) {
      return;
    }
    clipPath.reset();
    clipPath.addCircle(centerX, centerY, radius, Path.Direction.CW);
    canvas.save();
    canvas.clipPath(clipPath);
    float amplitude = Math.min(width, height) * WAVE_AMPLITUDE_RATIO;
    drawWave(canvas, width, height, amplitude, phase + (float) Math.PI, backWaterPaint, 0.035f);
    drawWave(canvas, width, height, amplitude, phase, waterPaint, 0f);
    canvas.restore();
  }

  private void drawWave(
      Canvas canvas,
      float width,
      float height,
      float amplitude,
      float wavePhase,
      Paint paint,
      float yOffsetRatio) {
    float top = height * (1f - level) + height * yOffsetRatio;
    wavePath.reset();
    wavePath.moveTo(0f, top + waveOffset(0f, width, amplitude, wavePhase));
    int steps = 28;
    for (int i = 1; i <= steps; i++) {
      float x = width * i / steps;
      wavePath.lineTo(x, top + waveOffset(x, width, amplitude, wavePhase));
    }
    wavePath.lineTo(width, height);
    wavePath.lineTo(0f, height);
    wavePath.close();
    canvas.drawPath(wavePath, paint);
  }

  private static float waveOffset(float x, float width, float amplitude, float wavePhase) {
    double angle = wavePhase + (x / width) * Math.PI * 2.0 * 1.25;
    return (float) (Math.sin(angle) * amplitude);
  }

  private static int withAlpha(int color, int alpha) {
    return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
  }
}
