package com.hhst.dydownloader;

import android.content.Context;
import com.hhst.dydownloader.douyin.AwemeProfile;
import com.hhst.dydownloader.douyin.MediaType;
import com.hhst.dydownloader.model.CardType;
import com.hhst.dydownloader.model.ResourceItem;
import java.util.ArrayList;
import java.util.List;

/** Converts parsed {@link AwemeProfile}s into {@link ResourceItem}s for the floating panel. */
public final class ProfileItemFactory {

  private ProfileItemFactory() {}

  public static List<ResourceItem> build(
      Context context, List<AwemeProfile> profiles, CardType rootType, String storageDir) {
    List<ResourceItem> items = new ArrayList<>(profiles.size());
    for (AwemeProfile profile : profiles) {
      String desc = profile.desc();
      if (desc == null || desc.isEmpty()) {
        desc = profile.awemeId();
      }
      List<ResourceItem> children = createChildItems(context, profile, desc, storageDir);
      boolean isLeaf = children.isEmpty();
      items.add(
          new ResourceItem(
              profile.platform(),
              null,
              -1L,
              rootType.getIconResId(),
              desc,
              profile.authorNickname(),
              rootType,
              profile.createTime() * 1000L,
              Math.max(1, children.size()),
              isLeaf,
              profile.thumbnailUrl(),
              isLeaf ? null : children,
              profile.awemeId(),
              profile.downloadUrls(),
              profile.mediaType() == MediaType.IMAGE,
              "",
              storageDir,
              profile.authorSecUserId()));
    }
    return items;
  }

  private static List<ResourceItem> createChildItems(
      Context context, AwemeProfile profile, String parentTitle, String storageDir) {
    if (profile.mediaType() == MediaType.IMAGE) {
      return createPhotoItems(context, profile, parentTitle, storageDir);
    }
    return createVideoItems(context, profile, parentTitle, storageDir);
  }

  private static ResourceItem createMediaItem(
      AwemeProfile profile,
      String title,
      CardType type,
      String thumbnailUrl,
      String sourceKey,
      List<String> downloadUrls,
      String storageDir,
      long fileSize) {
    return new ResourceItem(
        profile.platform(),
        null,
        -1L,
        type.getIconResId(),
        title,
        profile.authorNickname(),
        type,
        profile.createTime() * 1000L,
        0,
        true,
        thumbnailUrl,
        null,
        sourceKey,
        downloadUrls,
        type == CardType.PHOTO,
        "",
        storageDir,
        profile.authorSecUserId(),
        fileSize);
  }

  private static List<ResourceItem> createVideoItems(
      Context context, AwemeProfile profile, String parentTitle, String storageDir) {
    if (profile.downloadUrls().isEmpty()) {
      return List.of();
    }
    List<ResourceItem> items = new ArrayList<>(2);
    items.add(
        createMediaItem(
            profile,
            parentTitle,
            CardType.VIDEO,
            profile.thumbnailUrl(),
            profile.awemeId() + "#video",
            profile.downloadUrls(),
            storageDir,
            profile.sizeAt(0)));
    if (profile.thumbnailUrl() != null && !profile.thumbnailUrl().isBlank()) {
      items.add(
          createMediaItem(
              profile,
              context.getString(R.string.resource_video_cover_label, parentTitle),
              CardType.PHOTO,
              profile.thumbnailUrl(),
              profile.awemeId() + "#cover",
              List.of(profile.thumbnailUrl()),
              storageDir,
              0L));
    }
    return items;
  }

  private static List<ResourceItem> createPhotoItems(
      Context context, AwemeProfile profile, String parentTitle, String storageDir) {
    List<ResourceItem> photoItems = new ArrayList<>();
    int total = Math.max(profile.thumbnailUrls().size(), profile.downloadUrls().size());
    for (int i = 0; i < total; i++) {
      String thumbnailUrl =
          i < profile.thumbnailUrls().size() ? profile.thumbnailUrls().get(i) : "";
      MediaType mediaType = profile.mediaTypeAt(i);
      String photoDesc = context.getString(R.string.resource_photo_label, parentTitle, i + 1);
      String photoSourceKey = profile.awemeId() + "#photo:" + (i + 1);
      String liveSourceKey = profile.awemeId() + "#live:" + (i + 1);

      List<String> downloadUrls = List.of();
      if (i < profile.downloadUrls().size()) {
        String url = profile.downloadUrls().get(i);
        if (url != null && !url.isBlank()) {
          downloadUrls = List.of(url);
        }
      }
      if (downloadUrls.isEmpty() && thumbnailUrl != null && !thumbnailUrl.isBlank()) {
        downloadUrls = List.of(thumbnailUrl);
      }

      boolean livePhoto = mediaType == MediaType.VIDEO;
      photoItems.add(
          createMediaItem(
              profile,
              photoDesc,
              CardType.PHOTO,
              thumbnailUrl,
              livePhoto ? liveSourceKey : photoSourceKey,
              downloadUrls,
              storageDir,
              profile.sizeAt(i)));
    }
    return photoItems;
  }
}
