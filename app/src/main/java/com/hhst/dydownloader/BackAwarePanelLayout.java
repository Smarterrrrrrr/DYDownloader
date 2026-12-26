package com.hhst.dydownloader;

import android.content.Context;
import android.os.Build;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.widget.LinearLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import androidx.annotation.Nullable;

/** Root layout for the floating panel that lets the system back key collapse the panel. */
public class BackAwarePanelLayout extends LinearLayout {

  public interface BackListener {
    boolean onBack();
  }

  @Nullable private BackListener backListener;
  @Nullable private OnBackInvokedCallback systemBackCallback;

  public BackAwarePanelLayout(Context context) {
    this(context, null);
  }

  public BackAwarePanelLayout(Context context, @Nullable AttributeSet attrs) {
    this(context, attrs, 0);
  }

  public BackAwarePanelLayout(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
    super(context, attrs, defStyleAttr);
  }

  public void setBackListener(@Nullable BackListener listener) {
    this.backListener = listener;
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    // Android 13+ (and targetSdk 33+) routes back gestures through OnBackInvokedDispatcher
    // instead of delivering KEYCODE_BACK to the window.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      try {
        OnBackInvokedDispatcher dispatcher = findOnBackInvokedDispatcher();
        if (dispatcher != null) {
          systemBackCallback =
              () -> {
                if (backListener != null) {
                  backListener.onBack();
                }
              };
          dispatcher.registerOnBackInvokedCallback(
              OnBackInvokedDispatcher.PRIORITY_DEFAULT, systemBackCallback);
        }
      } catch (Exception ignored) {
      }
    }
  }

  @Override
  protected void onDetachedFromWindow() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && systemBackCallback != null) {
      try {
        OnBackInvokedDispatcher dispatcher = findOnBackInvokedDispatcher();
        if (dispatcher != null) {
          dispatcher.unregisterOnBackInvokedCallback(systemBackCallback);
        }
      } catch (Exception ignored) {
      }
      systemBackCallback = null;
    }
    super.onDetachedFromWindow();
  }

  @Override
  public boolean dispatchKeyEvent(KeyEvent event) {
    if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
      if (event.getAction() == KeyEvent.ACTION_UP
          && !event.isCanceled()
          && event.getRepeatCount() == 0
          && backListener != null) {
        backListener.onBack();
      }
      return true;
    }
    return super.dispatchKeyEvent(event);
  }
}
