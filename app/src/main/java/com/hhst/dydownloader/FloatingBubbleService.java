package com.hhst.dydownloader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.app.NotificationCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.hhst.dydownloader.adapter.Resource;
import com.hhst.dydownloader.douyin.AwemeProfile;
import com.hhst.dydownloader.douyin.DouyinDownloader;
import com.hhst.dydownloader.manager.DownloadQueue;
import com.hhst.dydownloader.manager.DownloadTask;
import com.hhst.dydownloader.model.AccountPage;
import com.hhst.dydownloader.model.CardType;
import com.hhst.dydownloader.model.Platform;
import com.hhst.dydownloader.model.ResourceItem;
import com.hhst.dydownloader.share.LinkResolver;
import com.hhst.dydownloader.share.ResourceProbeRouter;
import com.hhst.dydownloader.tiktok.TikTokDownloader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A draggable floating bubble that parses clipboard links and shows a half-screen result panel.
 * The panel is an overlay (not an Activity) so it works while other apps (e.g. Douyin) are open.
 */
public class FloatingBubbleService extends Service implements DownloadQueue.Listener {

  private static final String CHANNEL_ID = "floating_bubble";
  private static final int NOTIF_ID = 1001;
  public static final String ACTION_PARSE = "com.hhst.dydownloader.action.PARSE";

  private static volatile boolean sPanelShown = false;

  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable longPressClose = this::closeBubble;

  private WindowManager windowManager;
  private View bubbleView;
  private WindowManager.LayoutParams bubbleParams;
  private float startX, startY, touchStartX, touchStartY;
  private boolean moved;

  private View panelView;
  private WindowManager.LayoutParams panelParams;
  private boolean panelShown;

  private final ExecutorService parseExecutor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "dy-float-parse");
            t.setDaemon(true);
            return t;
          });
  private final AtomicInteger parseGeneration = new AtomicInteger(0);

  private RecyclerView panelRecycler;
  private Resource panelAdapter;
  private TextView panelTitle, panelEmpty;
  private View panelLoading;
  private View btnSelectAll, btnDownload;
  private final List<ResourceItem> allItems = new ArrayList<>();
  private final Set<String> selectedKeys = new HashSet<>();
  private final Set<String> queuedKeys = new HashSet<>();
  private final Map<String, Integer> progressByKey = new HashMap<>();
  private final Map<String, Long> sizeByKey = new HashMap<>();
  private String lastParsedText = "";

  private ClipboardManager clipboard;

  public static void start(Context context) {
    Intent intent = new Intent(context, FloatingBubbleService.class);
    try {
      context.startForegroundService(intent);
    } catch (Exception e) {
      context.startService(intent);
    }
  }

  public static void stop(Context context) {
    context.stopService(new Intent(context, FloatingBubbleService.class));
  }

  /** Called by the accessibility service when a new supported link is copied. */
  public static void requestParse(Context context, String text) {
    Intent intent =
        new Intent(context, FloatingBubbleService.class)
            .setAction(ACTION_PARSE)
            .putExtra("link", text);
    try {
      context.startForegroundService(intent);
    } catch (Exception e) {
      context.startService(intent);
    }
  }

  public static boolean isAvailable(Context context) {
    return Settings.canDrawOverlays(context);
  }

  @Override
  public void onCreate() {
    super.onCreate();
    windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
    startForegroundCompat();
    DownloadQueue.init(this);
    DownloadQueue.addListener(this);
    clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (!Settings.canDrawOverlays(this)) {
      stopSelf();
      return START_NOT_STICKY;
    }
    if (intent != null && ACTION_PARSE.equals(intent.getAction())) {
      if (sPanelShown) {
        String link = intent.getStringExtra("link");
        if (link != null && !link.isBlank()) {
          parse(link);
        }
      }
      return START_STICKY;
    }
    showBubble();
    return START_STICKY;
  }

  @Override
  public void onDestroy() {
    DownloadQueue.removeListener(this);
    removePanel();
    removeBubble();
    parseExecutor.shutdownNow();
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  // ---- Foreground notification ----

  private void startForegroundCompat() {
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    NotificationChannel channel =
        new NotificationChannel(
            CHANNEL_ID, getString(R.string.floating_window), NotificationManager.IMPORTANCE_MIN);
    channel.setShowBadge(false);
    nm.createNotificationChannel(channel);

    Intent openIntent = new Intent(this, MainActivity.class);
    PendingIntent contentIntent =
        PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

    Notification notification =
        new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(getString(R.string.floating_window))
            .setContentText(getString(R.string.floating_window_summary_on))
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build();
    try {
      startForeground(NOTIF_ID, notification);
    } catch (Exception ignored) {
    }
  }

  // ---- Bubble ----

  private void showBubble() {
    if (bubbleView != null) {
      return;
    }
    Context themed = new ContextThemeWrapper(this, R.style.Theme_DYDownloader);
    bubbleView = LayoutInflater.from(themed).inflate(R.layout.view_floating_bubble, null);
    int sizePx = dp(bubbleSizeDp());

    int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
    bubbleParams =
        new WindowManager.LayoutParams(
            sizePx,
            sizePx,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT);
    bubbleParams.gravity = Gravity.TOP | Gravity.START;
    bubbleParams.x = AppPrefs.getFloatingBubbleX(this, dp(16));
    bubbleParams.y = AppPrefs.getFloatingBubbleY(this, dp(260));

    applyBubbleSize(sizePx);
    bubbleView.setOnTouchListener(this::onBubbleTouch);
    try {
      windowManager.addView(bubbleView, bubbleParams);
    } catch (Exception e) {
      bubbleView = null;
    }
  }

  private void applyBubbleSize(int sizePx) {
    if (bubbleView == null) {
      return;
    }
    MaterialCardView card = bubbleView.findViewById(R.id.bubbleCard);
    if (card != null) {
      card.setRadius(sizePx / 2f);
    }
    ImageView icon = bubbleView.findViewById(R.id.bubbleIcon);
    if (icon != null) {
      int iconPx = (int) (sizePx * 0.45f);
      var lp = icon.getLayoutParams();
      if (lp != null) {
        lp.width = iconPx;
        lp.height = iconPx;
        icon.setLayoutParams(lp);
      }
    }
  }

  private int bubbleSizeDp() {
    switch (AppPrefs.getFloatingBubbleSize(this)) {
      case 0:
        return 48;
      case 2:
        return 84;
      default:
        return 64;
    }
  }

  private void removeBubble() {
    if (bubbleView != null && windowManager != null) {
      try {
        windowManager.removeView(bubbleView);
      } catch (Exception ignored) {
      }
      bubbleView = null;
    }
  }

  private boolean onBubbleTouch(View v, MotionEvent event) {
    switch (event.getAction()) {
      case MotionEvent.ACTION_DOWN:
        startX = bubbleParams.x;
        startY = bubbleParams.y;
        touchStartX = event.getRawX();
        touchStartY = event.getRawY();
        moved = false;
        handler.postDelayed(longPressClose, 600L);
        setBubbleFocusable(true);
        return true;
      case MotionEvent.ACTION_MOVE:
        float dx = event.getRawX() - touchStartX;
        float dy = event.getRawY() - touchStartY;
        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) {
          moved = true;
          handler.removeCallbacks(longPressClose);
          setBubbleFocusable(false);
        }
        bubbleParams.x = (int) (startX + dx);
        bubbleParams.y = (int) (startY + dy);
        try {
          windowManager.updateViewLayout(bubbleView, bubbleParams);
        } catch (Exception ignored) {
        }
        return true;
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
        handler.removeCallbacks(longPressClose);
        AppPrefs.setFloatingBubblePosition(this, bubbleParams.x, bubbleParams.y);
        if (!moved) {
          onBubbleClick();
        }
        setBubbleFocusable(false);
        return true;
      default:
        return false;
    }
  }

  private void setBubbleFocusable(boolean focusable) {
    if (bubbleView == null || windowManager == null) {
      return;
    }
    int newFlags = bubbleParams.flags;
    if (focusable) {
      newFlags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
    } else {
      newFlags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
    }
    if (newFlags == bubbleParams.flags) {
      return;
    }
    bubbleParams.flags = newFlags;
    try {
      windowManager.updateViewLayout(bubbleView, bubbleParams);
    } catch (Exception ignored) {
    }
  }

  private void onBubbleClick() {
    String text = readClipboard();
    if (text == null) {
      text = ClipboardAccessibilityService.readClipboardNow();
    }
    if (text == null || !LinkResolver.containsSupportedLink(text)) {
      Toast.makeText(this, R.string.clipboard_no_link_accessibility, Toast.LENGTH_SHORT).show();
      return;
    }
    expandPanel();
    parse(text);
  }

  private void closeBubble() {
    Toast.makeText(this, R.string.bubble_close_hint, Toast.LENGTH_SHORT).show();
    stopSelf();
  }

  // ---- Panel ----

  private void expandPanel() {
    if (panelShown) {
      return;
    }
    removeBubble();
    Context themed = new ContextThemeWrapper(this, R.style.Theme_DYDownloader);
    panelView = LayoutInflater.from(themed).inflate(R.layout.view_floating_panel, null);
    roundPanelCorners();

    panelRecycler = panelView.findViewById(R.id.panelRecycler);
    panelTitle = panelView.findViewById(R.id.panelTitle);
    panelEmpty = panelView.findViewById(R.id.panelEmpty);
    panelLoading = panelView.findViewById(R.id.panelLoading);
    btnSelectAll = panelView.findViewById(R.id.btnPanelSelectAll);
    btnDownload = panelView.findViewById(R.id.btnPanelDownload);

    panelRecycler.setLayoutManager(new GridLayoutManager(this, 2));
    panelAdapter =
        new Resource(
            allItems,
            new Resource.SelectionState() {
              @Override
              public boolean isSelected(ResourceItem item) {
                return selectedKeys.contains(item.key());
              }

              @Override
              public boolean isQueued(ResourceItem item) {
                return queuedKeys.contains(item.key());
              }

              @Override
              public boolean isDownloaded(ResourceItem item) {
                return false;
              }

              @Override
              public int getProgress(ResourceItem item) {
                Integer p = progressByKey.get(item.key());
                return p == null ? -1 : p;
              }

              @Override
              public long getFileSize(ResourceItem item) {
                Long s = sizeByKey.get(item.key());
                return s == null ? -1 : s;
              }
            },
            new Resource.Listener() {
              @Override
              public void onResourceClick(ResourceItem item) {
                toggleSelection(item);
              }

              @Override
              public void onResourceSelectToggle(ResourceItem item, int position) {
                toggleSelection(item);
              }
            },
            false);
    panelRecycler.setAdapter(panelAdapter);

    panelView.findViewById(R.id.btnPanelCollapse).setOnClickListener(v -> collapsePanel());
    btnSelectAll.setOnClickListener(v -> toggleSelectAll());
    btnDownload.setOnClickListener(v -> downloadSelected());
    panelView.setOnTouchListener(
        (v, event) -> {
          if (event.getAction() == MotionEvent.ACTION_OUTSIDE) {
            collapsePanel();
            return true;
          }
          return false;
        });

    int screenHeight = getResources().getDisplayMetrics().heightPixels;
    int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
    panelParams =
        new WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (int) (screenHeight * 0.62f),
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT);
    panelParams.gravity = Gravity.BOTTOM;

    try {
      windowManager.addView(panelView, panelParams);
      panelShown = true;
      sPanelShown = true;
      refreshUi();
    } catch (Exception e) {
      panelView = null;
      showBubble();
    }
  }

  private void roundPanelCorners() {
    View root = panelView.findViewById(R.id.panelRoot);
    if (root == null) {
      return;
    }
    float radius = getResources().getDisplayMetrics().density * 20f;
    GradientDrawable background = new GradientDrawable();
    background.setColor(
        MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface));
    background.setCornerRadii(new float[] {radius, radius, radius, radius, 0, 0, 0, 0});
    root.setBackground(background);
  }

  private void collapsePanel() {
    removePanel();
    showBubble();
  }

  private void removePanel() {
    if (panelView != null && windowManager != null) {
      try {
        windowManager.removeView(panelView);
      } catch (Exception ignored) {
      }
      panelView = null;
    }
    panelShown = false;
    sPanelShown = false;
    panelRecycler = null;
    panelAdapter = null;
  }

  // ---- Parse ----

  private void parse(String text) {
    ResourceProbeRouter.Plan plan = ResourceProbeRouter.plan(text);
    if (!plan.supported()) {
      showError(getString(R.string.invalid_supported_link));
      return;
    }
    lastParsedText = text;
    int generation = parseGeneration.incrementAndGet();
    selectedKeys.clear();
    allItems.clear();
    queuedKeys.clear();
    refreshUi();
    setLoading(true);
    setTitle(getString(R.string.resources));

    Platform platform = plan.platform();
    String cookie = AppPrefs.getCookie(this, platform);

    parseExecutor.execute(
        () -> {
          try {
            DouyinDownloader douyin = platform == Platform.DOUYIN ? new DouyinDownloader(cookie) : null;
            TikTokDownloader tikTok = platform == Platform.TIKTOK ? new TikTokDownloader(cookie) : null;
            String effectiveText = text;
            ResourceProbeRouter.Plan effectivePlan = plan;
            if (plan.probeKinds().size() > 1 && platform == Platform.DOUYIN) {
              String resolved = douyin.resolveShareUrl(text);
              if (resolved != null && !resolved.isBlank()) {
                ResourceProbeRouter.Plan refined = ResourceProbeRouter.plan(resolved);
                if (refined.supported() && refined.probeKinds().size() == 1) {
                  effectivePlan = refined;
                  effectiveText = resolved;
                }
              }
            }

            List<AwemeProfile> profiles;
            CardType rootType;
            boolean isTikTok = platform == Platform.TIKTOK;
            switch (effectivePlan.kind()) {
              case WORK -> {
                AwemeProfile p =
                    isTikTok
                        ? tikTok.collectWorkInfo(effectiveText)
                        : douyin.collectWorkInfo(effectiveText);
                profiles = List.of(p);
                rootType = CardType.ALBUM;
              }
              case MIX -> {
                profiles =
                    isTikTok
                        ? tikTok.collectMixWorksInfo(effectiveText)
                        : douyin.collectMixWorksInfo(effectiveText);
                rootType = CardType.COLLECTION;
              }
              case ACCOUNT -> {
                AccountPage page =
                    isTikTok
                        ? tikTok.loadAccountPage(effectiveText, null, "0")
                        : douyin.loadAccountPage(effectiveText, null, "0");
                profiles = page.profiles();
                rootType = CardType.COLLECTION;
              }
              default -> {
                profiles = List.of();
                rootType = CardType.ALBUM;
              }
            }

            List<ResourceItem> items =
                ProfileItemFactory.build(this, profiles, rootType, "");
            if (items.size() == 1
                && !items.get(0).isLeaf()
                && items.get(0).children() != null
                && !items.get(0).children().isEmpty()
                && effectivePlan.kind() != LinkResolver.LinkKind.ACCOUNT) {
              items = items.get(0).children();
            }
            final List<ResourceItem> finalItems = items;
            handler.post(
                () -> {
                  if (generation != parseGeneration.get()) {
                    return;
                  }
                  allItems.clear();
                  allItems.addAll(finalItems);
                  setTitle(resolveTitle(finalItems));
                  setLoading(false);
                  refreshUi();
                });
          } catch (Exception e) {
            handler.post(
                () -> {
                  if (generation != parseGeneration.get()) {
                    return;
                  }
                  setLoading(false);
                  showError(e.getMessage());
                });
          }
        });
  }

  private String resolveTitle(List<ResourceItem> items) {
    if (items.isEmpty()) {
      return getString(R.string.resource_no_works_found);
    }
    if (items.size() == 1) {
      return items.get(0).text();
    }
    return getString(R.string.resource_collected_resources);
  }

  private void showError(String message) {
    setLoading(false);
    if (panelEmpty != null) {
      panelEmpty.setText(message == null ? getString(R.string.resource_load_failed_title) : message);
      panelEmpty.setVisibility(View.VISIBLE);
    }
    refreshUi();
  }

  // ---- Selection / actions ----

  private void toggleSelection(ResourceItem item) {
    if (item == null) {
      return;
    }
    if (!selectedKeys.remove(item.key())) {
      selectedKeys.add(item.key());
    }
    refreshUi();
  }

  private void toggleSelectAll() {
    boolean allSelected = !allItems.isEmpty() && selectedKeys.size() == allItems.size();
    selectedKeys.clear();
    if (!allSelected) {
      for (ResourceItem item : allItems) {
        if (!queuedKeys.contains(item.key())) {
          selectedKeys.add(item.key());
        }
      }
    }
    refreshUi();
  }

  private void downloadSelected() {
    if (selectedKeys.isEmpty()) {
      Toast.makeText(this, R.string.delete_parsed_none_selected, Toast.LENGTH_SHORT).show();
      return;
    }
    List<ResourceItem> selected = new ArrayList<>();
    for (ResourceItem item : allItems) {
      if (selectedKeys.contains(item.key()) && !queuedKeys.contains(item.key())) {
        selected.add(item);
      }
    }
    if (selected.isEmpty()) {
      return;
    }
    int added = DownloadQueue.addAll(selected);
    selectedKeys.clear();
    refreshQueuedState();
    refreshUi();
    if (added == 0) {
      Toast.makeText(this, R.string.resource_already_in_downloads, Toast.LENGTH_SHORT).show();
    } else {
      Toast.makeText(this, getString(R.string.download_ongoing), Toast.LENGTH_SHORT).show();
    }
  }

  @Override
  public void onQueueChanged(List<DownloadTask> tasks) {
    refreshQueuedState(tasks);
  }

  private void refreshQueuedState() {
    refreshQueuedState(DownloadQueue.getTasks());
  }

  private void refreshQueuedState(List<DownloadTask> tasks) {
    queuedKeys.clear();
    Map<String, Integer> nextProgress = new HashMap<>();
    Map<String, Long> nextSize = new HashMap<>();
    if (tasks != null) {
      for (DownloadTask task : tasks) {
        DownloadTask.Status status = task.getStatus();
        String key = task.getResourceKey();
        long totalBytes = task.getTotalBytes();
        if (status == DownloadTask.Status.QUEUED) {
          queuedKeys.add(key);
          nextProgress.put(key, 0);
          if (totalBytes > 0) {
            nextSize.put(key, totalBytes);
          }
        } else if (status == DownloadTask.Status.DOWNLOADING) {
          queuedKeys.add(key);
          nextProgress.put(key, task.getProgress());
          if (totalBytes > 0) {
            nextSize.put(key, totalBytes);
          }
        } else if (status == DownloadTask.Status.COMPLETED) {
          nextProgress.put(key, 100);
          if (totalBytes > 0) {
            nextSize.put(key, totalBytes);
          }
        }
      }
    }
    boolean progressChanged = !progressByKey.equals(nextProgress);
    boolean sizeChanged = !sizeByKey.equals(nextSize);
    progressByKey.clear();
    progressByKey.putAll(nextProgress);
    sizeByKey.clear();
    sizeByKey.putAll(nextSize);
    if ((progressChanged || sizeChanged) && panelShown && panelAdapter != null) {
      panelAdapter.refreshSelectionState();
    }
  }

  private void refreshUi() {
    if (!panelShown || panelAdapter == null) {
      return;
    }
    panelAdapter.submitList(new ArrayList<>(allItems));
    panelAdapter.refreshSelectionState();
    boolean empty = allItems.isEmpty();
    panelEmpty.setVisibility(empty && panelLoading.getVisibility() != View.VISIBLE
        ? View.VISIBLE : View.GONE);
    boolean selectable = !allItems.isEmpty();
    btnSelectAll.setEnabled(selectable);
    btnDownload.setEnabled(!selectedKeys.isEmpty());
  }

  private void setLoading(boolean loading) {
    if (panelLoading != null) {
      panelLoading.setVisibility(loading ? View.VISIBLE : View.GONE);
    }
    if (panelEmpty != null) {
      panelEmpty.setVisibility(View.GONE);
    }
  }

  private void setTitle(String title) {
    if (panelTitle != null) {
      panelTitle.setText(title);
    }
  }

  // ---- Utils ----

  private String readClipboard() {
    ClipboardManager mgr = clipboard != null ? clipboard : (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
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

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }
}
