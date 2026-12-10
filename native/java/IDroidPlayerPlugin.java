package com.jakkgg.idroid;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;

import androidx.activity.result.ActivityResult;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Puente entre la interfaz (HTML) y Android:
 *  - elegir la carpeta de música una sola vez (permiso persistente) y listar sus canciones,
 *  - leer el título de las etiquetas de cada archivo,
 *  - reproducir con ExoPlayer dentro de un servicio (segundo plano real).
 */
@CapacitorPlugin(name = "IDroidPlayer")
public class IDroidPlayerPlugin extends Plugin {

    private static final String PREFS = "idroid";
    private static final String KEY_TREE = "tree_uri";

    // Hilos propios para trabajos lentos (leer etiquetas, listar carpetas, internet).
    // Capacitor ejecuta todos los métodos del plugin en UN solo hilo: si ese hilo está leyendo
    // 25 archivos, "reproducir" espera su turno y se nota como 2-4 s de silencio.
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> pending = new ArrayList<>();
    private MediaController controller;
    private boolean connecting = false;

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /* ------------------------------------------------------------------ */
    /* Conexión con el servicio de reproducción                            */
    /* ------------------------------------------------------------------ */

    private void withController(final Consumer<MediaController> job) {
        main.post(() -> {
            if (controller != null) {
                job.accept(controller);
                return;
            }
            pending.add(() -> job.accept(controller));
            if (connecting) return;
            connecting = true;
            final Context ctx = getContext();
            SessionToken token = new SessionToken(ctx, new ComponentName(ctx, MusicService.class));
            final ListenableFuture<MediaController> future =
                    new MediaController.Builder(ctx, token).buildAsync();
            future.addListener(() -> {
                try {
                    controller = future.get();
                    controller.addListener(playerListener);
                } catch (Exception e) {
                    connecting = false;
                    pending.clear();
                    return;
                }
                List<Runnable> run = new ArrayList<>(pending);
                pending.clear();
                for (Runnable r : run) r.run();
            }, ContextCompat.getMainExecutor(ctx));
        });
    }

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            emitState();
        }

        @Override
        public void onMediaItemTransition(MediaItem mediaItem, int reason) {
            emitState();
        }

        @Override
        public void onPlaybackStateChanged(int playbackState) {
            emitState();
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            JSObject o = new JSObject();
            o.put("message", String.valueOf(error.getMessage()));
            notifyListeners("error", o);
        }
    };

    private JSObject stateObj() {
        JSObject o = new JSObject();
        MediaController c = controller;
        if (c == null) {
            o.put("playing", false);
            o.put("id", "");
            o.put("pos", 0);
            o.put("dur", 0);
            return o;
        }
        MediaItem item = c.getCurrentMediaItem();
        long dur = c.getDuration();
        o.put("playing", c.isPlaying());
        o.put("wants", c.getPlayWhenReady());
        o.put("id", item == null ? "" : item.mediaId);
        o.put("pos", c.getCurrentPosition());
        o.put("dur", dur == C.TIME_UNSET ? 0 : dur);
        o.put("state", c.getPlaybackState());
        return o;
    }

    private void emitState() {
        notifyListeners("state", stateObj());
    }

    private static int repeatMode(String m) {
        if ("all".equals(m)) return Player.REPEAT_MODE_ALL;
        if ("one".equals(m)) return Player.REPEAT_MODE_ONE;
        return Player.REPEAT_MODE_OFF;
    }

    /* ------------------------------------------------------------------ */
    /* Reproducción                                                        */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void setQueue(final PluginCall call) {
        JSArray arr = call.getArray("items");
        final int index = call.getInt("index", 0);
        final long startMs = call.getLong("startMs", 0L);
        final String repeat = call.getString("repeat", "off");
        final boolean play = call.getBoolean("play", true);
        if (arr == null || arr.length() == 0) {
            call.reject("Sin canciones");
            return;
        }
        final List<MediaItem> items = new ArrayList<>();
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                MediaMetadata md = new MediaMetadata.Builder()
                        .setTitle(o.optString("title"))
                        .setArtist(o.optString("artist"))
                        .setAlbumTitle("iDroid")
                        .build();
                items.add(new MediaItem.Builder()
                        .setMediaId(o.getString("id"))
                        .setUri(Uri.parse(o.getString("uri")))
                        .setMediaMetadata(md)
                        .build());
            }
        } catch (JSONException e) {
            call.reject("Lista inválida");
            return;
        }
        withController(c -> {
            int start = Math.max(0, Math.min(index, items.size() - 1));
            c.setMediaItems(items, start, startMs);
            c.setRepeatMode(repeatMode(repeat));
            c.setShuffleModeEnabled(false); // el orden aleatorio lo arma la interfaz
            c.prepare();
            if (play) c.play(); else c.pause();
            call.resolve();
        });
    }

    @PluginMethod
    public void toggle(final PluginCall call) {
        withController(c -> {
            if (c.getPlayWhenReady() && c.getPlaybackState() != Player.STATE_ENDED) c.pause();
            else c.play();
            call.resolve();
        });
    }

    @PluginMethod
    public void play(final PluginCall call) {
        withController(c -> {
            c.play();
            call.resolve();
        });
    }

    @PluginMethod
    public void pause(final PluginCall call) {
        withController(c -> {
            c.pause();
            call.resolve();
        });
    }

    @PluginMethod
    public void stop(final PluginCall call) {
        withController(c -> {
            c.pause();
            c.seekTo(0);
            call.resolve();
        });
    }

    @PluginMethod
    public void next(final PluginCall call) {
        withController(c -> {
            if (c.hasNextMediaItem()) c.seekToNextMediaItem();
            else c.seekTo(0, 0L); // al final de la lista vuelve a la primera
            call.resolve();
        });
    }

    @PluginMethod
    public void previous(final PluginCall call) {
        withController(c -> {
            c.seekToPrevious(); // si pasaron más de 3 s reinicia la canción; si no, va a la anterior
            call.resolve();
        });
    }

    @PluginMethod
    public void seekTo(final PluginCall call) {
        final long ms = call.getLong("ms", 0L);
        withController(c -> {
            c.seekTo(Math.max(0L, ms));
            call.resolve();
        });
    }

    @PluginMethod
    public void seekBy(final PluginCall call) {
        final long ms = call.getLong("ms", 0L);
        withController(c -> {
            long t = Math.max(0L, c.getCurrentPosition() + ms);
            long d = c.getDuration();
            if (d != C.TIME_UNSET && t > d - 300) t = Math.max(0L, d - 300);
            c.seekTo(t);
            call.resolve();
        });
    }

    @PluginMethod
    public void setVolume(final PluginCall call) {
        final Double v = call.getDouble("volume", 1.0);
        withController(c -> {
            c.setVolume((float) Math.max(0.0, Math.min(1.0, v)));
            call.resolve();
        });
    }

    @PluginMethod
    public void setSpeed(final PluginCall call) {
        final Double speed = call.getDouble("speed", 1.0);
        final Double pitch = call.getDouble("pitch", 1.0);
        withController(c -> {
            c.setPlaybackParameters(new PlaybackParameters(speed.floatValue(), pitch.floatValue()));
            call.resolve();
        });
    }

    @PluginMethod
    public void setRepeat(final PluginCall call) {
        final String mode = call.getString("mode", "off");
        withController(c -> {
            c.setRepeatMode(repeatMode(mode));
            call.resolve();
        });
    }

    @PluginMethod
    public void getState(final PluginCall call) {
        if (controller == null) {
            // Todavía no hay reproductor conectado: no lo arrancamos solo para consultar.
            call.resolve(stateObj());
            return;
        }
        main.post(() -> call.resolve(stateObj()));
    }

    @PluginMethod
    public void ensureNotifications(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(getContext(), Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
                && getActivity() != null) {
            ActivityCompat.requestPermissions(
                    getActivity(), new String[]{Manifest.permission.POST_NOTIFICATIONS}, 4242);
        }
        call.resolve();
    }

    /* ------------------------------------------------------------------ */
    /* Carpeta de música                                                   */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void pickFolder(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(call, i, "pickFolderResult");
    }

    @ActivityCallback
    private void pickFolderResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        if (result.getResultCode() != Activity.RESULT_OK || data == null || data.getData() == null) {
            call.reject("cancelled");
            return;
        }
        Uri tree = data.getData();
        try {
            getContext().getContentResolver()
                    .takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception e) {
            call.reject("No se pudo guardar el permiso de la carpeta");
            return;
        }
        prefs().edit().putString(KEY_TREE, tree.toString()).apply();
        JSObject o = new JSObject();
        o.put("uri", tree.toString());
        o.put("name", treeName(tree));
        call.resolve(o);
    }

    @PluginMethod
    public void getFolder(PluginCall call) {
        String saved = prefs().getString(KEY_TREE, null);
        JSObject o = new JSObject();
        if (saved != null) {
            for (UriPermission p : getContext().getContentResolver().getPersistedUriPermissions()) {
                if (p.isReadPermission() && p.getUri().toString().equals(saved)) {
                    o.put("uri", saved);
                    o.put("name", treeName(Uri.parse(saved)));
                    break;
                }
            }
        }
        call.resolve(o);
    }

    private String treeName(Uri tree) {
        try {
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree));
            try (Cursor c = getContext().getContentResolver().query(
                    doc, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
            }
        } catch (Exception ignored) {
        }
        return "iDroid";
    }

    private static boolean isAudio(String name, String mime) {
        if (mime != null && mime.startsWith("audio/")) return true;
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".aac") || n.endsWith(".ogg")
                || n.endsWith(".oga") || n.endsWith(".opus") || n.endsWith(".wav") || n.endsWith(".flac")
                || n.endsWith(".weba");
    }

    private void walk(Uri tree, String docId, String relPath, int depth, String tape, JSArray out) {
        if (depth > 12) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] proj = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        List<String[]> dirs = new ArrayList<>();
        try (Cursor c = getContext().getContentResolver().query(children, proj, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? 0L : c.getLong(3);
                long mod = c.isNull(4) ? 0L : c.getLong(4);
                if (id == null || name == null || name.startsWith(".")) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    dirs.add(new String[]{id, name});
                } else if (isAudio(name, mime)) {
                    JSObject f = new JSObject();
                    f.put("key", relPath + name);
                    f.put("name", name);
                    f.put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, id).toString());
                    f.put("tape", tape);
                    f.put("size", size);
                    f.put("mod", mod);
                    out.put(f);
                }
            }
        }
        for (String[] d : dirs) {
            // Primer nivel de subcarpetas = playlist; lo que está más adentro pertenece a esa playlist.
            walk(tree, d[0], relPath + d[1] + "/", depth + 1, depth == 0 ? d[1] : tape, out);
        }
    }

    @PluginMethod
    public void listFolder(final PluginCall call) {
        final String uriStr = call.getString("uri");
        if (uriStr == null) {
            call.reject("Falta la carpeta");
            return;
        }
        io.execute(() -> {
            try {
                Uri tree = Uri.parse(uriStr);
                JSArray out = new JSArray();
                walk(tree, DocumentsContract.getTreeDocumentId(tree), "", 0, "", out);
                JSObject res = new JSObject();
                res.put("files", out);
                res.put("name", treeName(tree));
                call.resolve(res);
            } catch (Exception e) {
                call.reject("No se pudo leer la carpeta: " + e.getMessage());
            }
        });
    }

    /* ------------------------------------------------------------------ */
    /* Títulos desde las etiquetas del archivo (Propiedades → Título)      */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void readTitles(final PluginCall call) {
        final JSArray uris = call.getArray("uris");
        if (uris == null) {
            call.reject("Faltan archivos");
            return;
        }
        io.execute(() -> {
            JSObject titles = new JSObject();
            JSObject artists = new JSObject();
            JSObject durs = new JSObject();
            for (int i = 0; i < uris.length(); i++) {
                String u;
                try {
                    u = uris.getString(i);
                } catch (JSONException e) {
                    continue;
                }
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                try {
                    r.setDataSource(getContext(), Uri.parse(u));
                    String t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                    if (t != null && !t.trim().isEmpty()) titles.put(u, t.trim());
                    String a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                    if (a == null || a.trim().isEmpty()) a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST);
                    if (a != null && !a.trim().isEmpty()) artists.put(u, a.trim());
                    String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) durs.put(u, Long.parseLong(d.trim()) / 1000L);
                } catch (Exception ignored) {
                } finally {
                    try {
                        r.release();
                    } catch (Exception ignored) {
                    }
                }
            }
            JSObject res = new JSObject();
            res.put("titles", titles);
            res.put("artists", artists);
            res.put("durs", durs);
            call.resolve(res);
        });
    }

    /* ------------------------------------------------------------------ */
    /* Internet (Google Drive y letras): sin pasar por CORS del WebView    */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void httpGet(final PluginCall call) {
        final String u = call.getString("url");
        if (u == null || !u.startsWith("https://")) {
            call.reject("URL inválida");
            return;
        }
        io.execute(() -> {
            HttpURLConnection con = null;
            try {
                con = (HttpURLConnection) new URL(u).openConnection();
                con.setConnectTimeout(8000);
                con.setReadTimeout(15000);
                con.setRequestProperty("User-Agent", "iDroid/1.0 (reproductor personal)");
                con.setRequestProperty("Accept", "application/json");
                int code = con.getResponseCode();
                InputStream in = code >= 400 ? con.getErrorStream() : con.getInputStream();
                String body = "";
                if (in != null) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bo.write(buf, 0, n);
                        if (bo.size() > 4000000) break;
                    }
                    body = bo.toString("UTF-8");
                    in.close();
                }
                JSObject res = new JSObject();
                res.put("status", code);
                res.put("body", body);
                call.resolve(res);
            } catch (Exception e) {
                call.reject("Sin conexión: " + e.getMessage());
            } finally {
                if (con != null) con.disconnect();
            }
        });
    }
}
