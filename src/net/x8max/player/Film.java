package net.x8max.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.net.Uri;
import android.view.Surface;
import androidx.media3.common.*;
import androidx.media3.exoplayer.*;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.*;

final class Film {
  final ExoPlayer player;
  private final Library files;
  private final SharedPreferences prefs;
  volatile int offsetMs;
  private boolean restoreTracks;
  Film(Context context, Library files, SharedPreferences prefs, Surface surface, Player.Listener listener,
      int offset) {
    this.files = files;
    this.prefs = prefs;
    offsetMs = offset;
    DefaultRenderersFactory defaults = new DefaultRenderersFactory(context);
    RenderersFactory factory = (handler, video, audio, text, metadata) -> {
      Renderer[] renderers = defaults.createRenderers(handler, video, audio, text, metadata);
      for (int i = 0; i < renderers.length; i++) {
        int type = renderers[i].getTrackType();
        if (type == C.TRACK_TYPE_VIDEO || type == C.TRACK_TYPE_TEXT) {
          renderers[i] = new ForwardingRenderer(renderers[i]) {
            @Override
            public void render(long positionUs, long elapsedRealtimeUs) throws ExoPlaybackException {
              super.render(positionUs - offsetMs * 1000L, elapsedRealtimeUs);
            }
          };
        }
      }
      return renderers;
    };
    DefaultLoadControl buffers = new DefaultLoadControl.Builder()
                                     .setBufferDurationsMs(3000, 12000, 500, 1200)
                                     .setTargetBufferBytes(12 << 20)
                                     .build();
    player = new ExoPlayer.Builder(context, factory).setLoadControl(buffers).build();
    player.setAudioAttributes(AudioAttributes.DEFAULT, true);
    player.setVideoSurface(surface);
    player.addListener(listener);
    player.addListener(new Player.Listener() {
      @Override
      public void onTracksChanged(Tracks tracks) {
        if (!restoreTracks || tracks.getGroups().isEmpty())
          return;
        restoreTracks = false;
        for (int type : new int[] {C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT}) {
          String id = prefs.getString("track" + type, null);
          if (id != null)
            try {
              select(context.getResources(), type, id);
            } catch (IllegalArgumentException | IndexOutOfBoundsException ignored) {
            }
        }
      }
    });
  }
  void load(long position, boolean play) {
    List<MediaItem.SubtitleConfiguration> subs = new ArrayList<>();
    for (File f : files.subtitles()) {
      subs.add(new MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f))
                   .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                   .setLabel(prefs.getString(f.getName(), f.getName()))
                   .setId(f.getName())
                   .build());
    }
    restoreTracks = true;
    player.setMediaItem(
        new MediaItem.Builder().setUri(Uri.fromFile(files.movie)).setSubtitleConfigurations(subs).build(),
        position);
    player.prepare();
    player.setPlayWhenReady(play);
  }
  JSONArray tracks(Resources language, int type) throws JSONException {
    JSONArray list = new JSONArray();
    List<Tracks.Group> groups = player.getCurrentTracks().getGroups();
    for (int g = 0; g < groups.size(); g++) {
      Tracks.Group group = groups.get(g);
      if (group.getType() != type)
        continue;
      for (int i = 0; i < group.length; i++) {
        if (!group.isTrackSupported(i))
          continue;
        Format f = group.getTrackFormat(i);
        String title = f.label != null ? f.label
            : f.language != null       ? f.language
                                       : language.getString(R.string.track_number, list.length() + 1);
        list.put(new JSONObject()
                     .put("id", g + "-" + i)
                     .put("title", title)
                     .put("selected", group.isTrackSelected(i)));
      }
    }
    return list;
  }
  void select(Resources language, int type, String id) {
    TrackSelectionParameters.Builder b =
        player.getTrackSelectionParameters().buildUpon().clearOverridesOfType(type);
    if (id.equals("off") && type == C.TRACK_TYPE_TEXT)
      b.setTrackTypeDisabled(type, true);
    else {
      String[] ids = id.split("-");
      int g = Integer.parseInt(ids[0]), i = Integer.parseInt(ids[1]);
      Tracks.Group group = player.getCurrentTracks().getGroups().get(g);
      if (group.getType() != type || !group.isTrackSupported(i))
        throw new IllegalArgumentException(language.getString(R.string.track_unavailable));
      b.setTrackTypeDisabled(type, false)
          .addOverride(new TrackSelectionOverride(group.getMediaTrackGroup(), Collections.singletonList(i)));
    }
    player.setTrackSelectionParameters(b.build());
    prefs.edit().putString("track" + type, id).apply();
  }
}
