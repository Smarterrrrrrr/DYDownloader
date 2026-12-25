package com.hhst.dydownloader;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;
import com.hhst.dydownloader.share.LinkResolver;

/**
 * Reads the clipboard in the background (Android 10+ blocks ordinary background apps from reading
 * the clipboard, but accessibility services are exempt). This lets the floating bubble parse links
 * while the user is inside Douyin, and auto-detect newly copied links.
 */
public class ClipboardAccessibilityService extends AccessibilityService {

  private static ClipboardAccessibilityService instance;

  private ClipboardManager clipboard;
  private String lastText = "";

  public static boolean isRunning() {
    return instance != null;
  }

  /** Reads the clipboard through the accessibility service (works even in the background). */
  public static String readClipboardNow() {
    ClipboardAccessibilityService service = instance;
    if (service == null) {
      return null;
    }
    return service.readClipboard();
  }

  public static void openSettings(Context context) {
    try {
      context.startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
    } catch (Exception ignored) {
    }
  }

  @Override
  protected void onServiceConnected() {
    super.onServiceConnected();
    instance = this;
    clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
    if (clipboard != null) {
      clipboard.addPrimaryClipChangedListener(this::onClipboardChanged);
    }
  }

  private void onClipboardChanged() {
    String text = readClipboard();
    if (text == null || text.equals(lastText)) {
      return;
    }
    if (!LinkResolver.containsSupportedLink(text)) {
      return;
    }
    lastText = text;
    FloatingBubbleService.requestParse(this, text);
  }

  private String readClipboard() {
    ClipboardManager mgr = clipboard;
    if (mgr == null || !mgr.hasPrimaryClip()) {
      return null;
    }
    CharSequence clip = mgr.getPrimaryClip().getItemAt(0).coerceToText(this);
    if (clip == null) {
      return null;
    }
    String text = clip.toString().trim();
    return text.isEmpty() ? null : text;
  }

  @Override
  public void onAccessibilityEvent(AccessibilityEvent event) {}

  @Override
  public void onInterrupt() {}

  @Override
  public boolean onUnbind(Intent intent) {
    if (clipboard != null) {
      clipboard.removePrimaryClipChangedListener(this::onClipboardChanged);
    }
    clipboard = null;
    instance = null;
    return super.onUnbind(intent);
  }

  @Override
  public void onDestroy() {
    instance = null;
    super.onDestroy();
  }
}
