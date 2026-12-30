package it.sbixify.app;

import android.Manifest;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.IntentFilter;
import android.database.Cursor;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageInstaller;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMetadataRetriever;
import android.media.MediaFormat;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.view.Window;
import android.view.WindowManager;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plugin nativo di Sbixify.
 *
 *  - request():       richieste HTTP fatte dal telefono (non dal WebView): niente CORS, header
 *                     liberi (User-Agent, Origin, Referer) e IP del telefono, come Echo Music.
 *  - startProxy():    mini-server su 127.0.0.1 che inoltra lo stream audio di googlevideo a blocchi
 *                     da 1 MB con gli header del client YouTube (il WebView non puo' mandarli).
 *  - proxyInfo():     ultimo stato HTTP del proxy (per la diagnostica).
 *  - setBarColors():  colore di barra di stato e barra di navigazione.
 *  - vibrate():       vibrazione (il WebView non supporta navigator.vibrate).
 *  - downloadUpdate(): scarica l'APK nuovo con il gestore download di sistema (solo su richiesta); a fine
 *                     download apre direttamente l'installazione (o manda una notifica che la apre).
 *  - getCutoutInsets(): ingombro del foro fotocamera a sinistra/destra (per la schermata testi).
 *  - setScreenMode(): orientamento orizzontale forzato + schermo sempre acceso (schermata testi).
 *  - takeSharedText(): testo ricevuto dal menu Condividi di Android (es. link di una playlist Spotify).
 *  - requestBatteryExemption(): esclude l'app dal risparmio batteria (musica in background).
 *  - exitApp():       chiusura completa (ferma notifica e servizio).
 *  - setMediaInfo():  notifica multimediale + servizio in primo piano (la musica continua a schermo
 *                     spento) con i pulsanti precedente / play-pausa / successivo.
 */
@CapacitorPlugin(name = "NativeHttp")
public class NativeHttpPlugin extends Plugin {

    private static final long CHUNK = 1024L * 1024L;

    private ServerSocket serverSocket;
    private int proxyPort = 0;
    private String proxyToken = "";
    private volatile int lastStatus = 0;
    private volatile String lastError = "";

    private static NativeHttpPlugin instanceRef;

    @Override
    public void load() {
        instanceRef = this;
        // Riaperta dal tasto play dell'auto: dice alla pagina di far partire il brano
        long cold = MediaService.coldPlayAt;
        if (cold != 0 && android.os.SystemClock.elapsedRealtime() - cold < 60000L) {
            MediaService.coldPlayAt = 0;
            emit("coldplay", 0);
        }
        try {
            // Avvio da "Condividi" con l'app chiusa: l'intent iniziale contiene il testo condiviso.
            // Se l'app e' stata riaperta dalla lista delle app recenti, quell'intent e' vecchio: si ignora.
            Intent first = getActivity().getIntent();
            if (first != null && (first.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
                captureShare(first);
            }
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ condivisione da altre app

    private static volatile String sharedText = null;

    private static void captureShare(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String t = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (t != null && t.length() > 0) {
                sharedText = t;
            }
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getDataString() != null) {
            sharedText = intent.getDataString();
        } else if ("android.media.action.MEDIA_PLAY_FROM_SEARCH".equals(action)) {
            // Comando vocale (Gemini / Assistente): "metti <brano> su Sbixify"
            String q = intent.getStringExtra("query");
            String title = intent.getStringExtra("android.intent.extra.title");
            String artist = intent.getStringExtra("android.intent.extra.artist");
            String text = "";
            if (title != null && title.trim().length() > 0) {
                text = ((artist != null ? artist.trim() + " " : "") + title.trim()).trim();
            } else if (q != null) {
                text = q.trim();
            }
            // senza testo ("metti musica su Sbixify") riprende l'ultimo brano
            sharedText = text.length() > 0 ? "sbixify://search/" + Uri.encode(text) : "sbixify://resume";
        }
    }

    /** App gia' aperta e riportata in primo piano da "Condividi" (launchMode singleTask). */
    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        captureShare(intent);
    }

    /**
     * Scorciatoie dinamiche (una per playlist): compaiono tenendo premuta l'icona e nell'azione "Apri applicazione
     * o esegui azione applicazione" delle routine Samsung. Ognuna apre l'app con un indirizzo sbixify://play/<chiave>,
     * che la pagina riconosce (vedi captureShare / takeSharedText) e avvia.
     */
    @PluginMethod
    public void setShortcuts(PluginCall call) {
        try {
            if (Build.VERSION.SDK_INT < 25) {
                call.resolve();
                return;
            }
            com.getcapacitor.JSArray arr = call.getArray("items");
            Context ctx = getContext();
            android.content.pm.ShortcutManager sm =
                    (android.content.pm.ShortcutManager) ctx.getSystemService(Context.SHORTCUT_SERVICE);
            if (sm == null || arr == null) {
                call.resolve();
                return;
            }
            int max = Math.min(sm.getMaxShortcutCountPerActivity(), 12);
            java.util.ArrayList<android.content.pm.ShortcutInfo> list = new java.util.ArrayList<android.content.pm.ShortcutInfo>();
            for (int i = 0; i < arr.length() && list.size() < max; i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                String id = o.optString("id", "");
                String label = o.optString("label", "");
                String key = o.optString("key", "");
                if (id.length() == 0 || label.length() == 0 || key.length() == 0) {
                    continue;
                }
                Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse("sbixify://play/" + Uri.encode(key)), ctx, MainActivity.class);
                String shortLabel = label.length() > 24 ? label.substring(0, 23) + "\u2026" : label;
                android.content.pm.ShortcutInfo si = new android.content.pm.ShortcutInfo.Builder(ctx, id)
                        .setShortLabel(shortLabel)
                        .setLongLabel(label.length() > 60 ? label.substring(0, 59) + "\u2026" : label)
                        .setIcon(android.graphics.drawable.Icon.createWithResource(ctx, ctx.getApplicationInfo().icon))
                        .setIntent(it)
                        .build();
                list.add(si);
            }
            sm.setDynamicShortcuts(list);
            call.resolve();
        } catch (Exception e) {
            call.resolve();
        }
    }

    @PluginMethod
    public void takeSharedText(PluginCall call) {
        String t = sharedText;
        sharedText = null;
        JSObject res = new JSObject();
        res.put("text", t == null ? "" : t);
        call.resolve(res);
    }

    /**
     * Pulsanti della notifica / blocco schermo -> JavaScript. Le azioni restano in coda e la pagina
     * le ritira con pollActions() (piu' semplice e affidabile di un listener nel WebView).
     */
    private final ConcurrentLinkedQueue<String[]> actionQueue = new ConcurrentLinkedQueue<String[]>();

    void emit(String action, double positionSec) {
        actionQueue.add(new String[]{action, String.valueOf(positionSec)});
        while (actionQueue.size() > 20) {
            actionQueue.poll();
        }
    }

    @PluginMethod
    public void pollActions(PluginCall call) {
        JSArray arr = new JSArray();
        String[] a;
        while ((a = actionQueue.poll()) != null) {
            JSObject o = new JSObject();
            o.put("action", a[0]);
            o.put("position", Double.parseDouble(a[1]));
            arr.put(o);
        }
        JSObject res = new JSObject();
        res.put("actions", arr);
        call.resolve(res);
    }

    // ------------------------------------------------------------------ request()

    @PluginMethod
    public void request(final PluginCall call) {
        final String urlStr = call.getString("url");
        if (urlStr == null) {
            call.reject("url mancante");
            return;
        }
        final String method = call.getString("method", "GET");
        final JSObject headers = call.getObject("headers", new JSObject());
        final String body = call.getString("body");
        final int timeout = call.getInt("timeout", 15000);

        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(urlStr).openConnection();
                    conn.setRequestMethod(method);
                    conn.setConnectTimeout(timeout);
                    conn.setReadTimeout(timeout);
                    conn.setInstanceFollowRedirects(true);

                    Iterator<String> keys = headers.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        conn.setRequestProperty(k, headers.getString(k));
                    }

                    if (body != null) {
                        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                        conn.setDoOutput(true);
                        conn.setFixedLengthStreamingMode(bytes.length);
                        OutputStream os = conn.getOutputStream();
                        os.write(bytes);
                        os.close();
                    }

                    int status = conn.getResponseCode();
                    InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    String text = "";
                    if (is != null) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) != -1) {
                            out.write(buf, 0, n);
                        }
                        is.close();
                        text = new String(out.toByteArray(), StandardCharsets.UTF_8);
                    }

                    JSObject res = new JSObject();
                    res.put("status", status);
                    res.put("data", text);
                    call.resolve(res);
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()), e);
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            }
        }).start();
    }

    // ------------------------------------------------------------------ proxy audio

    @PluginMethod
    public void startProxy(PluginCall call) {
        try {
            synchronized (this) {
                if (serverSocket == null || serverSocket.isClosed()) {
                    serverSocket = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
                    proxyPort = serverSocket.getLocalPort();
                    proxyToken = UUID.randomUUID().toString().replace("-", "");
                    startAcceptLoop();
                }
            }
            JSObject res = new JSObject();
            res.put("port", proxyPort);
            res.put("token", proxyToken);
            call.resolve(res);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()), e);
        }
    }

    @PluginMethod
    public void proxyInfo(PluginCall call) {
        JSObject res = new JSObject();
        res.put("status", lastStatus);
        res.put("error", lastError);
        call.resolve(res);
    }

    private void startAcceptLoop() {
        final ServerSocket server = serverSocket;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!server.isClosed()) {
                    try {
                        final Socket client = server.accept();
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handleClient(client);
                            }
                        }).start();
                    } catch (IOException e) {
                        break;
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** Richiesta a YouTube di un blocco di byte (con gli header che servono a googlevideo). */
    private HttpURLConnection openUp(URL u, String ua, long from, long to) throws IOException {
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Range", "bytes=" + from + "-" + to);
        c.setRequestProperty("User-Agent", ua != null && ua.length() > 0 ? ua : "Mozilla/5.0");
        c.setRequestProperty("Origin", "https://music.youtube.com");
        c.setRequestProperty("Referer", "https://music.youtube.com/");
        c.setRequestProperty("Accept-Encoding", "identity");
        return c;
    }

    private void writeSimple(OutputStream out, int code, String text) throws IOException {
        String h = "HTTP/1.1 " + code + " " + text + "\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private void handleClient(Socket client) {
        HttpURLConnection up = null;
        try {
            client.setSoTimeout(30000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
            OutputStream out = new BufferedOutputStream(client.getOutputStream());

            String reqLine = reader.readLine();
            if (reqLine == null) {
                return;
            }
            String rangeHeader = null;
            String line;
            while ((line = reader.readLine()) != null && line.length() > 0) {
                if (line.regionMatches(true, 0, "Range:", 0, 6)) {
                    rangeHeader = line.substring(6).trim();
                }
            }

            String[] parts = reqLine.split(" ");
            if (parts.length < 2 || !"GET".equals(parts[0])) {
                writeSimple(out, 405, "Method Not Allowed");
                return;
            }

            String path = parts[1];
            int qi = path.indexOf('?');
            String query = qi >= 0 ? path.substring(qi + 1) : "";
            String token = null;
            String target = null;
            String ua = null;
            for (String kv : query.split("&")) {
                int eq = kv.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String k = kv.substring(0, eq);
                String v = URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                if (k.equals("t")) {
                    token = v;
                } else if (k.equals("u")) {
                    target = v;
                } else if (k.equals("ua")) {
                    ua = v;
                }
            }

            // Solo con il token dell'app e solo verso googlevideo: nessun altro puo' usarlo come proxy
            if (token == null || !token.equals(proxyToken) || target == null) {
                writeSimple(out, 403, "Forbidden");
                return;
            }
            URL u = new URL(target);
            String host = u.getHost();
            if (!"https".equals(u.getProtocol()) || host == null || !host.endsWith(".googlevideo.com")) {
                writeSimple(out, 403, "Forbidden");
                return;
            }

            long start = 0;
            long end = -1;
            if (rangeHeader != null) {
                Matcher m = Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(rangeHeader);
                if (m.find()) {
                    if (m.group(1).length() > 0) {
                        start = Long.parseLong(m.group(1));
                    }
                    if (m.group(2).length() > 0) {
                        end = Long.parseLong(m.group(2));
                    }
                }
            }
            long cap = start + CHUNK - 1;
            long clientEnd = end;                       // fine richiesta dal client (-1 = fino alla fine del file)
            long firstEnd = (end < 0 || end > cap) ? cap : end;

            up = openUp(u, ua, start, firstEnd);

            int status = up.getResponseCode();
            lastStatus = status;
            lastError = status >= 400 ? "HTTP " + status : "";
            if (status >= 400) {
                writeSimple(out, status, "Upstream Error");
                return;
            }

            String contentType = up.getContentType();
            if (contentType == null) {
                contentType = "application/octet-stream";
            }
            String contentRange = up.getHeaderField("Content-Range");
            int length = up.getContentLength();

            // Dimensione totale del file (da "Content-Range: bytes a-b/TOTALE")
            long total = -1;
            if (status == 206 && contentRange != null) {
                int sl = contentRange.lastIndexOf('/');
                if (sl >= 0) {
                    try {
                        total = Long.parseLong(contentRange.substring(sl + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            // YouTube accetta solo blocchi da 1 MB, ma i player nativi (MediaPlayer, ExoPlayer) si aspettano che la
            // risposta copra TUTTO l'intervallo richiesto: se la chiudiamo dopo 1 MB credono che il brano sia finito
            // (di qui il salto al brano dopo quando si sposta la barra). Allora promettiamo l'intervallo intero e
            // scarichiamo i blocchi successivi da YouTube uno dopo l'altro, dentro la stessa risposta.
            long fullEnd = -1;
            if (total > 0) {
                fullEnd = total - 1;
                if (clientEnd >= 0 && clientEnd < fullEnd) {
                    fullEnd = clientEnd;
                }
            }
            boolean chain = status == 206 && total > 0 && fullEnd > firstEnd;

            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(status == 206 ? "206 Partial Content" : "200 OK").append("\r\n");
            h.append("Content-Type: ").append(contentType).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            if (chain) {
                h.append("Content-Range: bytes ").append(start).append("-").append(fullEnd).append("/").append(total).append("\r\n");
                h.append("Content-Length: ").append(fullEnd - start + 1).append("\r\n");
            } else {
                if (contentRange != null) {
                    h.append("Content-Range: ").append(contentRange).append("\r\n");
                }
                if (length >= 0) {
                    h.append("Content-Length: ").append(length).append("\r\n");
                }
            }
            h.append("Access-Control-Allow-Origin: *\r\n");
            h.append("Connection: close\r\n\r\n");
            out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));

            InputStream in = up.getInputStream();
            byte[] buf = new byte[16384];
            int n;
            long sent = 0;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                sent += n;
            }
            if (chain) {
                long next = start + sent;
                while (next <= fullEnd) {
                    try {
                        up.disconnect();
                    } catch (Exception ignored) {
                    }
                    long e2 = Math.min(fullEnd, next + CHUNK - 1);
                    up = openUp(u, ua, next, e2);
                    int st2 = up.getResponseCode();
                    lastStatus = st2;
                    if (st2 != 206) {
                        lastError = "HTTP " + st2;
                        break;
                    }
                    InputStream in2 = up.getInputStream();
                    long got = 0;
                    while ((n = in2.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        got += n;
                    }
                    if (got <= 0) {
                        break;
                    }
                    next += got;
                }
            }
            out.flush();
        } catch (Exception e) {
            // Il browser chiude spesso la connessione (salti, cambio brano): normale
            if (lastStatus == 0 || lastStatus >= 400) {
                lastError = String.valueOf(e.getMessage());
            }
        } finally {
            try {
                if (up != null) {
                    up.disconnect();
                }
            } catch (Exception ignored) {
            }
            try {
                client.close();
            } catch (Exception ignored) {
            }
        }
    }

    // App in primo piano? (per decidere se aprire subito l'installazione o mandare una notifica)
    private static volatile boolean appVisible = false;

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        appVisible = true;
        if (barsGuardInstalled && getActivity() != null) getActivity().runOnUiThread(this::enforceBarIcons);
    }

    @Override
    protected void handleOnPause() {
        appVisible = false;
        super.handleOnPause();
    }

    @Override
    protected void handleOnDestroy() {
        try {
            if (updateReceiver != null) {
                getContext().unregisterReceiver(updateReceiver);
                updateReceiver = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Exception ignored) {
        }
        try {
            // La pagina (e con lei l'audio) non esiste piu': niente notifica "fantasma" che sembra suonare
            releaseExo();
            getContext().stopService(new Intent(getContext(), MediaService.class));
        } catch (Exception ignored) {
        }
        super.handleOnDestroy();
    }

    // ------------------------------------------------------------------ vibrazione

    @PluginMethod
    public void vibrate(PluginCall call) {
        try {
            Vibrator v;
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) getContext().getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                v = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                v = (Vibrator) getContext().getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (v == null || !v.hasVibrator()) {
                call.resolve();
                return;
            }

            JSArray pattern = call.getArray("pattern");
            if (pattern != null && pattern.length() > 0) {
                // Come navigator.vibrate([vibra, pausa, vibra...]); Android vuole una pausa iniziale
                long[] timings = new long[pattern.length() + 1];
                timings[0] = 0;
                for (int i = 0; i < pattern.length(); i++) {
                    timings[i + 1] = pattern.getLong(i);
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createWaveform(timings, -1));
                } else {
                    v.vibrate(timings, -1);
                }
            } else {
                long ms = call.getInt("ms", 20);
                if (ms < 1) {
                    ms = 1;
                }
                if (ms > 2000) {
                    ms = 2000;
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(ms);
                }
            }
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ notifica multimediale

    static class MediaInfo {
        String title = "";
        String artist = "";
        String album = "";
        String artwork = "";
        boolean playing = false;
        long positionMs = 0;
        long durationMs = 0;
    }

    /** "Appari sopra altre app": serve ad Android per lasciare riaprire Sbixify dal tasto play dell'auto. */
    @PluginMethod
    public void getOverlayStatus(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(getContext()));
        call.resolve(r);
    }

    @PluginMethod
    public void requestOverlay(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getContext().getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    // =====================================================================================
    // Player audio NATIVO come in Echo Music: ExoPlayer + MediaSession di Media3.
    // L'audio non esce piu' dal WebView e lo stato che vede l'auto (play/pausa, posizione, durata, titolo)
    // lo genera Media3 direttamente dal player, senza codice nostro in mezzo.
    // La pagina web comanda il player tramite un finto <audio> (NativeAudioElement in index.html) e riceve
    // gli eventi (playing, pause, ended...) dal player: anche i comandi dell'auto passano da qui.
    // =====================================================================================
    static volatile NativeHttpPlugin audioInst;
    static androidx.media3.exoplayer.ExoPlayer exo;
    static androidx.media3.session.MediaSession m3;
    private static final android.os.Handler mpHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private static int mpGen = 0;
    private static String mpUrl = "";
    private static String mpMediaId = "sbx";
    private static String mpMetaKey = "";
    private static boolean mpMetaSent = false;
    private static float mpVol = 1f;
    private static boolean mpMuted = false;
    // Guadagno extra (dB) deciso dalla pagina: normalizzazione per brano + potenziamento scelto in Impostazioni.
    // > 0 si applica con LoudnessEnhancer, < 0 abbassando il volume del player (mai oltre 1.0).
    private static float mpGainDb = 0f;
    private static android.media.audiofx.LoudnessEnhancer mpEnh = null;
    private static int mpEnhSession = -1;

    private static void applyExoVolume() {
        if (exo == null) {
            return;
        }
        float v = mpMuted ? 0f : mpVol;
        if (mpGainDb < 0f) {
            v = (float) (v * Math.pow(10.0, mpGainDb / 20.0));
        }
        exo.setVolume(Math.max(0f, Math.min(1f, v)));
        applyEnhancer();
    }

    private static void applyEnhancer() {
        try {
            if (exo == null) {
                return;
            }
            int sid = exo.getAudioSessionId();
            int mb = mpGainDb > 0f ? Math.round(mpGainDb * 100f) : 0;
            if (mpEnh != null && mpEnhSession != sid) {
                try { mpEnh.release(); } catch (Exception ignored) { }
                mpEnh = null;
            }
            if (mpEnh == null) {
                if (mb == 0 || sid == androidx.media3.common.C.AUDIO_SESSION_ID_UNSET) {
                    return;
                }
                mpEnh = new android.media.audiofx.LoudnessEnhancer(sid);
                mpEnhSession = sid;
            }
            mpEnh.setTargetGain(mb);
            mpEnh.setEnabled(mb > 0);
        } catch (Exception ignored) {
        }
    }
    private static final Runnable mpTick = new Runnable() {
        @Override
        public void run() {
            try {
                if (exo != null && exo.isPlaying()) {
                    emitAudio("tick", 0, 0);
                    mpHandler.postDelayed(this, 1000);
                }
            } catch (Exception ignored) {
            }
        }
    };

    // Tasto avanti/indietro TENUTO PREMUTO sull'auto (Uconnect manda "avanzamento veloce" / "riavvolgimento"):
    // finche' il tasto resta premuto il brano scorre in avanti o indietro, al rilascio si ferma.
    private static int scanDir = 0;
    private static long scanStartedAt = 0;
    private static final Runnable scanTick = new Runnable() {
        @Override
        public void run() {
            try {
                if (scanDir == 0 || exo == null) {
                    scanDir = 0;
                    return;
                }
                if (!exo.getPlayWhenReady()) {          // messo in pausa: lo scorrimento finisce
                    scanDir = 0;
                    scheduleResync();
                    return;
                }
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - scanStartedAt > 60000) {      // sicurezza estrema: se il rilascio non arriva mai
                    scanDir = 0;
                    return;
                }
                long dur = exo.getDuration();
                long target = exo.getCurrentPosition() + scanDir * 4000L;   // 4 s ogni 0,4 s: circa 10 volte la velocita'
                boolean stop = false;
                if (target <= 0) {
                    target = 0;
                    stop = true;
                }
                if (dur > 0 && target > dur - 1500) {   // non si arriva fino alla fine: il brano successivo lo decide l'app
                    target = Math.max(0, dur - 1500);
                    stop = true;
                }
                exo.seekTo(target);
                if (stop) {
                    scanDir = 0;
                    scheduleResync();
                    return;
                }
                mpHandler.postDelayed(this, 400);
            } catch (Exception e) {
                scanDir = 0;
            }
        }
    };

    private static void startScan(int dir) {
        if (scanDir == dir) {
            return;
        }
        scanDir = dir;
        scanStartedAt = android.os.SystemClock.elapsedRealtime();
        mpHandler.removeCallbacks(scanTick);
        mpHandler.post(scanTick);
    }

    private static void stopScan() {
        boolean was = scanDir != 0;
        scanDir = 0;
        mpHandler.removeCallbacks(scanTick);
        mpHandler.removeCallbacks(scanAutoStop);
        if (was) {
            scheduleResync();
        }
    }

    // Dopo uno scorrimento a colpi di seekTo la pagina puo' restare con lo stato "in caricamento" e senza
    // i "tick" di posizione (il contatore si blocca anche se l'audio va). A scorrimento finito, dopo un attimo,
    // si rimanda alla pagina lo stato reale del player e si riavvia il ciclo dei tick.
    private static final Runnable resyncRun = new Runnable() {
        @Override
        public void run() {
            try {
                if (exo == null || scanDir != 0) {
                    return;
                }
                mpHandler.removeCallbacks(mpTick);
                if (exo.getPlayWhenReady() && exo.getPlaybackState() == androidx.media3.common.Player.STATE_READY) {
                    emitAudio("playing", 0, 0);
                    mpHandler.postDelayed(mpTick, 1000);
                } else if (exo.getPlayWhenReady() && exo.getPlaybackState() == androidx.media3.common.Player.STATE_BUFFERING) {
                    mpHandler.postDelayed(this, 300);   // ancora in caricamento: riprova tra poco
                }
            } catch (Exception ignored) {
            }
        }
    };

    private static void scheduleResync() {
        mpHandler.removeCallbacks(resyncRun);
        mpHandler.postDelayed(resyncRun, 350);
    }

    // Se l'auto manda il comando "avanzamento veloce" come comando e non come tasto (senza segnale di rilascio),
    // lo scorrimento dura 3 secondi e si rinnova a ogni comando ripetuto.
    private static final Runnable scanAutoStop = new Runnable() {
        @Override
        public void run() {
            stopScan();
        }
    };

    // Watchdog: lo scorrimento si ferma da solo se non arrivano piu' eventi del tasto.
    // L'Uconnect (come molte autoradio) puo' non mandare mai il "rilascio": senza watchdog lo scorrimento
    // continuava fino a fine/inizio brano.
    private static boolean upSeen = false;          // true dopo aver visto almeno un rilascio vero dall'auto
    static final boolean DEBUG_KEYS = true;         // mostra un toast con il tasto ricevuto (mettere false a test finito)

    private static void armScanWatchdog(long ms) {
        mpHandler.removeCallbacks(scanAutoStop);
        mpHandler.postDelayed(scanAutoStop, ms);
    }

    private static void debugKey(String msg) {
        if (!DEBUG_KEYS) {
            return;
        }
        try {
            NativeHttpPlugin p = instanceRef;
            if (p != null && p.getContext() != null) {
                android.widget.Toast.makeText(p.getContext(), msg, android.widget.Toast.LENGTH_SHORT).show();
            }
        } catch (Exception ignored) {
        }
    }

    // Lo scorrimento dura fino a 60 s da solo (limite in scanTick) e si ferma se si preme di nuovo lo stesso tasto.
    // Comandi ripetuti ravvicinati (< 1,2 s) = lo stesso tasto ancora tenuto premuto; un comando dopo una pausa piu'
    // lunga = nuovo tocco = stop.
    private static long lastCmdAt = 0;
    private static long lastKeyAt = 0;
    private static boolean keyHeld = false;
    private static final long NEW_PRESS_GAP_MS = 300;

    static void startScanTimed(int dir) {
        long now = android.os.SystemClock.elapsedRealtime();
        boolean newPress = now - lastCmdAt > NEW_PRESS_GAP_MS;
        lastCmdAt = now;
        if (scanDir == dir && newPress) {
            stopScan();
            debugKey("stop scorrimento (nuovo tocco)");
            return;
        }
        startScan(dir);
        debugKey("cmd " + (dir > 0 ? "FF" : "REW"));
    }

    private static final androidx.media3.session.MediaSession.Callback sessionCallback =
            new androidx.media3.session.MediaSession.Callback() {
                @Override
                public boolean onMediaButtonEvent(androidx.media3.session.MediaSession session,
                                                  androidx.media3.session.MediaSession.ControllerInfo controller,
                                                  Intent intent) {
                    try {
                        android.view.KeyEvent ke = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                        if (ke != null) {
                            int code = ke.getKeyCode();
                            if (code == android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                                    || code == android.view.KeyEvent.KEYCODE_MEDIA_REWIND) {
                                int dir = code == android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ? 1 : -1;
                                if (ke.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                                    long now = android.os.SystemClock.elapsedRealtime();
                                    boolean newPress = ke.getRepeatCount() == 0
                                            && (!keyHeld || now - lastKeyAt > NEW_PRESS_GAP_MS);
                                    keyHeld = true;
                                    lastKeyAt = now;
                                    mpHandler.removeCallbacks(scanAutoStop);
                                    if (scanDir != 0 && (scanDir != dir || newPress)) {
                                        stopScan();     // nuovo tocco (stesso tasto o opposto) = stop
                                    } else if (scanDir == 0 && newPress) {
                                        startScan(dir); // parte e prosegue da solo (max 60 s)
                                    }
                                    // DOWN ripetuti mentre il tasto e' tenuto: ignorati
                                    debugKey((dir > 0 ? "FF" : "REW") + " DOWN rep=" + ke.getRepeatCount());
                                } else if (ke.getAction() == android.view.KeyEvent.ACTION_UP) {
                                    upSeen = true;
                                    keyHeld = false;    // il rilascio NON ferma piu' lo scorrimento
                                    debugKey((dir > 0 ? "FF" : "REW") + " UP");
                                }
                                return true;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    return false;
                }
            };

    /** Player esposto alla MediaSession: aggiunge "brano successivo / precedente" (li decide la pagina web). */
    static final class SbxPlayer extends androidx.media3.common.ForwardingPlayer {
        SbxPlayer(androidx.media3.common.Player p) {
            super(p);
        }

        @Override
        public androidx.media3.common.Player.Commands getAvailableCommands() {
            return super.getAvailableCommands().buildUpon()
                    .add(COMMAND_SEEK_TO_NEXT)
                    .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_PREVIOUS)
                    .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(COMMAND_SEEK_FORWARD)
                    .add(COMMAND_SEEK_BACK)
                    .remove(COMMAND_SET_REPEAT_MODE)      // la coda e il repeat li gestisce l'app, non gli altoparlanti/l'auto
                    .remove(COMMAND_SET_SHUFFLE_MODE)
                    .build();
        }

        @Override
        public boolean isCommandAvailable(int command) {
            if (command == COMMAND_SET_REPEAT_MODE || command == COMMAND_SET_SHUFFLE_MODE) {
                return false;
            }
            if (command == COMMAND_SEEK_TO_NEXT || command == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
                    || command == COMMAND_SEEK_TO_PREVIOUS || command == COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                    || command == COMMAND_SEEK_FORWARD || command == COMMAND_SEEK_BACK) {
                return true;
            }
            return super.isCommandAvailable(command);
        }

        // Richieste dall'esterno (Echo, auto, cuffie) a brano FINITO: non devono far ripartire il brano appena finito,
        // perche' e' l'app a passare al successivo. I comandi dell'app stessa non passano da qui.
        @Override
        public void pause() {
            if (scanDir != 0) {         // play/pausa durante lo scorrimento: ferma lo scorrimento E mette davvero in pausa
                stopScan();             // (l'auto abbassa il volume al "pause": il player deve fermarsi sul serio)
            }
            super.pause();
        }

        @Override
        public void play() {
            if (scanDir != 0) {
                stopScan();             // poi prosegue: riprende/continua la riproduzione normalmente
            }
            if (getPlaybackState() == androidx.media3.common.Player.STATE_ENDED) {
                return;
            }
            super.play();
        }

        @Override
        public void setPlayWhenReady(boolean playWhenReady) {
            if (scanDir != 0) {
                stopScan();
            }
            if (playWhenReady && getPlaybackState() == androidx.media3.common.Player.STATE_ENDED) {
                return;
            }
            super.setPlayWhenReady(playWhenReady);
        }

        @Override
        public void seekToDefaultPosition() {
            if (getPlaybackState() == androidx.media3.common.Player.STATE_ENDED) {
                return;
            }
            super.seekToDefaultPosition();
        }

        @Override
        public void setRepeatMode(int repeatMode) {
        }

        @Override
        public int getRepeatMode() {
            return androidx.media3.common.Player.REPEAT_MODE_OFF;
        }

        @Override
        public void setShuffleModeEnabled(boolean shuffleModeEnabled) {
        }

        @Override
        public boolean getShuffleModeEnabled() {
            return false;
        }

        @Override
        public void seekForward() {
            startScanTimed(1);
        }

        @Override
        public void seekBack() {
            startScanTimed(-1);
        }

        @Override
        public boolean hasNextMediaItem() {
            return true;
        }

        @Override
        public boolean hasPreviousMediaItem() {
            return true;
        }

        @Override
        public void seekToNext() {
            skipFromSession("next");
        }

        @Override
        public void seekToNextMediaItem() {
            skipFromSession("next");
        }

        @Override
        public void seekToPrevious() {
            skipFromSession("previous");
        }

        @Override
        public void seekToPreviousMediaItem() {
            skipFromSession("previous");
        }
    }

    private static void skipFromSession(String action) {
        if (scanDir != 0) {             // durante lo scorrimento avanti/indietro brano servono solo a fermarlo
            stopScan();
            debugKey("stop scorrimento");
            return;
        }
        NativeHttpPlugin p = instanceRef;
        if (p != null) {
            p.emit(action, 0);
        }
    }

    private static void emitAudio(String ev, int what, int extra) {
        try {
            NativeHttpPlugin p = instanceRef;
            if (p == null) {
                return;
            }
            JSObject o = new JSObject();
            o.put("ev", ev);
            o.put("gen", mpGen);
            double pos = 0;
            double dur = -1;
            boolean playing = false;
            if (exo != null) {
                long ps = exo.getCurrentPosition();
                if (ps >= 0) {
                    pos = ps / 1000.0;
                }
                long d = exo.getDuration();
                if (d > 0) {
                    dur = d / 1000.0;
                }
                playing = exo.isPlaying();
            }
            o.put("pos", pos);
            o.put("dur", dur);
            o.put("playing", playing);
            o.put("what", what);
            o.put("extra", extra);
            p.notifyListeners("nativeAudio", o);
        } catch (Exception ignored) {
        }
    }

    private static androidx.media3.common.MediaItem buildItem(String url, String mediaId, String title,
                                                              String artist, String album, String artwork, long durationMs) {
        androidx.media3.common.MediaMetadata.Builder mb = new androidx.media3.common.MediaMetadata.Builder()
                .setTitle(title)
                .setDisplayTitle(title)
                .setArtist(artist)
                .setAlbumTitle(album);
        if (artwork != null && (artwork.startsWith("https://") || artwork.startsWith("http://"))) {
            mb.setArtworkUri(Uri.parse(artwork));
        }
        if (durationMs > 0) {
            mb.setDurationMs(durationMs);
        }
        return new androidx.media3.common.MediaItem.Builder()
                .setMediaId(mediaId)
                .setUri(url)
                .setMediaMetadata(mb.build())
                .build();
    }

    // Watchdog sullo stallo: dopo una telefonata (pausa lunga) la connessione verso YouTube puo' essere morta
    // e il player resta in "caricamento" per sempre vicino alla fine: niente audio, niente "ended", niente "error".
    // L'auto continua a far correre il minutaggio e poi lo riporta indietro di qualche secondo, in loop.
    // Se il player e' bloccato in caricamento da piu' di 8 s: negli ultimi 12 s si considera il brano finito
    // (la pagina passa al successivo), altrimenti si segnala errore e la pagina rigenera l'URL e riprende da li'.
    private static long stallSince = 0;
    private static final Runnable stallCheck = new Runnable() {
        @Override
        public void run() {
            try {
                if (exo != null) {
                    boolean stalled = exo.getPlayWhenReady()
                            && exo.getPlaybackState() == androidx.media3.common.Player.STATE_BUFFERING
                            && mpMetaSent && scanDir == 0;
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (!stalled) {
                        stallSince = 0;
                    } else if (stallSince == 0) {
                        stallSince = now;
                    } else if (now - stallSince > 8000) {
                        stallSince = 0;
                        if (nearEnd(12000)) {
                            forceEnded();
                        } else {
                            emitAudio("error", -3, 0);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            mpHandler.postDelayed(this, 1000);
        }
    };

    /** Vero se la durata e' nota e mancano al massimo ms millisecondi alla fine. */
    private static boolean nearEnd(long ms) {
        try {
            if (exo == null) {
                return false;
            }
            long dur = exo.getDuration();
            long pos = exo.getCurrentPosition();
            return dur > 0 && pos >= 0 && dur - pos <= ms;
        } catch (Exception e) {
            return false;
        }
    }

    /** Fine brano "forzata": ferma il player (prima, cosi' la pausa non si sovrappone al brano dopo) e avvisa la pagina. */
    private static void forceEnded() {
        try {
            mpHandler.removeCallbacks(mpTick);
            if (exo != null) {
                exo.pause();
            }
        } catch (Exception ignored) {
        }
        emitAudio("ended", 0, 0);
    }

    /** Crea ExoPlayer e la sessione Media3 (una volta sola). Solo sul thread principale. */
    private static void ensureExo(Context ctx) {
        if (exo != null) {
            return;
        }
        Context app = ctx.getApplicationContext();
        androidx.media3.common.AudioAttributes aa = new androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                .build();
        exo = new androidx.media3.exoplayer.ExoPlayer.Builder(app)
                .setAudioAttributes(aa, true)
                .setHandleAudioBecomingNoisy(true)
                .build();
        applyExoVolume();
        exo.setRepeatMode(androidx.media3.common.Player.REPEAT_MODE_OFF);
        mpHandler.removeCallbacks(stallCheck);
        mpHandler.postDelayed(stallCheck, 1000);
        exo.addListener(new androidx.media3.common.Player.Listener() {
            @Override
            public void onAudioSessionIdChanged(int audioSessionId) {
                applyEnhancer();
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == androidx.media3.common.Player.STATE_READY) {
                    if (!mpMetaSent) {
                        mpMetaSent = true;
                        emitAudio("loadedmetadata", 0, 0);
                    }
                } else if (state == androidx.media3.common.Player.STATE_BUFFERING) {
                    if (exo != null && exo.getPlayWhenReady() && mpMetaSent) {
                        emitAudio("waiting", 0, 0);
                    }
                } else if (state == androidx.media3.common.Player.STATE_ENDED) {
                    mpHandler.removeCallbacks(mpTick);
                    emitAudio("ended", 0, 0);
                }
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                mpHandler.removeCallbacks(mpTick);
                if (isPlaying) {
                    emitAudio("playing", 0, 0);
                    mpHandler.postDelayed(mpTick, 1000);
                }
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                if (!playWhenReady) {
                    emitAudio("pause", 0, 0);
                }
            }

            // Perdita TEMPORANEA del focus audio (es. si apre un video di Instagram, una chiamata, un altro
            // player): ExoPlayer lascia playWhenReady a true ma sospende la riproduzione, quindi
            // onPlayWhenReadyChanged non scatta e la pagina non sapeva nulla: il timer andava avanti da solo
            // senza audio. Qui avvisiamo la pagina con "pause": il contatore si ferma alla posizione reale.
            // Quando il focus torna ExoPlayer riparte da solo e onIsPlayingChanged(true) manda "playing".
            @Override
            public void onPlaybackSuppressionReasonChanged(int reason) {
                if (reason != androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    mpHandler.removeCallbacks(mpTick);
                    emitAudio("pause", 0, 0);
                }
            }

            @Override
            public void onPlayerError(androidx.media3.common.PlaybackException error) {
                mpHandler.removeCallbacks(mpTick);
                // Errore di rete negli ultimi secondi (tipico dopo una lunga pausa, es. una telefonata: l'ultimo
                // blocco da YouTube non arriva piu'): il brano e' di fatto finito, si passa al successivo.
                if (nearEnd(12000)) {
                    forceEnded();
                    return;
                }
                emitAudio("error", error.errorCode, 0);
            }

            @Override
            public void onPositionDiscontinuity(androidx.media3.common.Player.PositionInfo oldPosition,
                                                androidx.media3.common.Player.PositionInfo newPosition, int reason) {
                if (reason == androidx.media3.common.Player.DISCONTINUITY_REASON_SEEK) {
                    emitAudio("tick", 0, 0);
                }
            }
        });
        PendingIntent open = null;
        try {
            Intent li = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
            if (li != null) {
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    flags |= PendingIntent.FLAG_IMMUTABLE;
                }
                open = PendingIntent.getActivity(app, 0, li, flags);
            }
        } catch (Exception ignored) {
        }
        androidx.media3.session.MediaSession.Builder sb =
                new androidx.media3.session.MediaSession.Builder(app, new SbxPlayer(exo)).setId("sbixify").setCallback(sessionCallback);
        if (open != null) {
            sb.setSessionActivity(open);
        }
        m3 = sb.build();
    }

    /** Libera player e sessione (chiusura app / stop). */
    static void releaseExo() {
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    mpHandler.removeCallbacks(mpTick);
                    mpHandler.removeCallbacks(stallCheck);
                    if (m3 != null) {
                        m3.release();
                        m3 = null;
                    }
                    if (mpEnh != null) {
                        try { mpEnh.release(); } catch (Exception ignored) { }
                        mpEnh = null;
                    }
                    if (exo != null) {
                        exo.release();
                        exo = null;
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** Pausa immediata dal tasto "pausa" della notifica (senza aspettare la pagina web). */
    static void pauseFromNotification() {
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (exo != null) {
                        exo.pause();
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    @PluginMethod
    public void audioLoad(final PluginCall call) {
        final String url = call.getString("url", "");
        final int gen = call.getInt("gen", 0);
        final long startMs = Math.round(call.getDouble("startSec", 0.0) * 1000.0);
        final boolean autoplay = Boolean.TRUE.equals(call.getBoolean("autoplay", false));
        final String title = call.getString("title", "");
        final String artist = call.getString("artist", "");
        final String album = call.getString("album", "");
        final String artwork = call.getString("artwork", "");
        final long durMs = Math.round(call.getDouble("durationSec", 0.0) * 1000.0);
        final Context ctx = getContext();
        audioInst = this;
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    ensureExo(ctx);
                    mpGen = gen;
                    mpUrl = url;
                    mpMediaId = "sbx-" + gen;
                    mpMetaKey = title + "|" + artist + "|" + album + "|" + artwork;
                    mpMetaSent = false;
                    mpHandler.removeCallbacks(mpTick);
                    exo.setMediaItem(buildItem(url, mpMediaId, title, artist, album, artwork, durMs), startMs);
                    exo.setPlayWhenReady(autoplay);
                    exo.prepare();
                } catch (Exception e) {
                    emitAudio("error", -2, 0);
                }
            }
        });
        call.resolve();
    }

    @PluginMethod
    public void audioPlay(PluginCall call) {
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (exo == null) {
                        return;
                    }
                    if (exo.getPlaybackState() == androidx.media3.common.Player.STATE_IDLE && exo.getMediaItemCount() > 0) {
                        exo.prepare();
                    } else if (exo.getPlaybackState() == androidx.media3.common.Player.STATE_ENDED) {
                        exo.seekToDefaultPosition();
                    }
                    exo.play();
                } catch (Exception ignored) {
                }
            }
        });
        call.resolve();
    }

    @PluginMethod
    public void audioPause(PluginCall call) {
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (exo != null) {
                        exo.pause();
                    }
                } catch (Exception ignored) {
                }
            }
        });
        call.resolve();
    }

    /**
     * Chiamato dalla pagina quando l'app torna in primo piano mentre pensa di star suonando: se il player
     * nativo in realta' e' fermo (focus audio perso mentre la pagina era in background, evento di pausa non
     * arrivato) la pagina viene allineata; se sta suonando, si rimanda solo la posizione reale.
     */
    @PluginMethod
    public void audioSync(PluginCall call) {
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (exo == null) {
                        return;
                    }
                    if (exo.isPlaying()) {
                        emitAudio("tick", 0, 0);
                        mpHandler.removeCallbacks(mpTick);
                        mpHandler.postDelayed(mpTick, 1000);
                    } else if (!exo.getPlayWhenReady()
                            || exo.getPlaybackSuppressionReason() != androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        emitAudio("pause", 0, 0);
                    }
                } catch (Exception ignored) {
                }
            }
        });
        call.resolve();
    }

    @PluginMethod
    public void audioSeek(PluginCall call) {
        final long ms = Math.round(call.getDouble("sec", 0.0) * 1000.0);
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (exo != null && exo.getMediaItemCount() > 0) {
                        exo.seekTo(ms);
                    }
                } catch (Exception ignored) {
                }
            }
        });
        call.resolve();
    }

    @PluginMethod
    public void audioVolume(PluginCall call) {
        final double v = call.getDouble("vol", 1.0);
        final boolean muted = Boolean.TRUE.equals(call.getBoolean("muted", false));
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    mpVol = (float) Math.max(0.0, Math.min(1.0, v));
                    mpMuted = muted;
                    if (exo != null) {
                        applyExoVolume();
                    }
                } catch (Exception ignored) {
                }
            }
        });
        call.resolve();
    }

    /** Guadagno in dB (normalizzazione + potenziamento): vedi mpGainDb. */
    @PluginMethod
    public void audioGain(PluginCall call) {
        final double db = call.getDouble("db", 0.0);
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    mpGainDb = (float) Math.max(-24.0, Math.min(18.0, db));
                    applyExoVolume();
                } catch (Exception ignored) {
                }
            }
        });
        call.resolve();
    }

    /** "Stop" della pagina tra un brano e l'altro: solo pausa, cosi' la sessione resta col titolo (niente "buco" per l'auto). */
    @PluginMethod
    public void audioStop(PluginCall call) {
        mpHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (exo != null) {
                        exo.pause();
                    }
                } catch (Exception ignored) {
                }
            }
        });
        call.resolve();
    }

    @PluginMethod
    public void setMediaInfo(PluginCall call) {
        try {
            MediaInfo info = new MediaInfo();
            info.title = call.getString("title", "");
            info.artist = call.getString("artist", "");
            info.album = call.getString("album", "");
            info.artwork = call.getString("artwork", "");
            info.playing = Boolean.TRUE.equals(call.getBoolean("playing", false));
            Double pos = call.getDouble("position", 0.0);
            Double dur = call.getDouble("duration", 0.0);
            info.positionMs = (long) (pos.doubleValue() * 1000.0);
            info.durationMs = (long) (dur.doubleValue() * 1000.0);
            MediaService.submit(getContext(), info);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void stopMedia(PluginCall call) {
        try {
            releaseExo();
            getContext().stopService(new Intent(getContext(), MediaService.class));
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void requestNotificationPermission(PluginCall call) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && getContext().checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                getActivity().requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 4711);
            }
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    /**
     * Servizio in primo piano di tipo "mediaPlayback": tiene vivo il processo (e quindi l'audio del
     * WebView) a schermo spento e disegna la notifica multimediale con i controlli.
     */
    /**
     * Tiene il processo attivo mentre si scarica: senza un servizio in primo piano Android congela
     * l'app in background (download fermo e tasto Annulla che non risponde).
     */
    public static class DownloadService extends Service {
        static volatile boolean active = false;
        private static volatile DownloadService instance;
        private static volatile Notification current;
        private PowerManager.WakeLock wakeLock;
        private WifiManager.WifiLock wifiLock;

        static synchronized void update(Context ctx, Notification n, boolean ongoing) {
            current = n;
            if (ongoing) {
                if (active) return;
                active = true;
                try {
                    Intent i = new Intent(ctx, DownloadService.class);
                    if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
                    else ctx.startService(i);
                } catch (Exception e) {
                    active = false; // riprova al prossimo aggiornamento
                }
            } else {
                active = false;
                // se il servizio non e' ancora partito, si chiude da solo in onStartCommand
                if (instance != null) instance.finish();
            }
        }

        private void finish() {
            stopForeground(false); // la notifica finale resta visibile
            stopSelf();
        }

        @Override
        public void onCreate() {
            super.onCreate();
            instance = this;
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sbixify:download");
                wakeLock.acquire(6L * 60L * 60L * 1000L);
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "sbixify:download");
                wifiLock.acquire();
            } catch (Exception ignored) {
            }
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            synchronized (DownloadService.class) {
                if (current == null) { stopSelf(); return START_NOT_STICKY; }
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(DOWNLOAD_NOTIFICATION_ID, current, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(DOWNLOAD_NOTIFICATION_ID, current);
                }
                if (!active) finish();
            }
            return START_NOT_STICKY;
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        @Override
        public void onTaskRemoved(Intent rootIntent) {
            active = false;
            stopForeground(true);
            stopSelf();
            super.onTaskRemoved(rootIntent);
        }

        @Override
        public void onDestroy() {
            instance = null;
            try {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
                if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
            } catch (Exception ignored) {
            }
            super.onDestroy();
        }
    }

    public static class MediaService extends Service {
        static final String CHANNEL_ID = "sbixify_playback";
        static final int NOTIF_ID = 4711;
        static final String ACT_PLAY = "it.sbixify.app.PLAY";
        static final String ACT_PAUSE = "it.sbixify.app.PAUSE";
        static final String ACT_NEXT = "it.sbixify.app.NEXT";
        static final String ACT_PREV = "it.sbixify.app.PREV";
        static final String ACT_STOP = "it.sbixify.app.STOP";
        // Tasto play dall'auto / Bluetooth con l'app chiusa: parte il servizio e riapre l'app
        static final String ACT_COLD = "it.sbixify.app.COLD";
        static volatile long coldPlayAt = 0;
        // Con il telefono bloccato l'app riaperta dal play dell'auto deve potersi mostrare sopra il blocco schermo
        static volatile boolean showOverLock = false;

        static volatile MediaService instance;
        static volatile MediaInfo pending;

        // Cuffie/auricolari Bluetooth o cavo che si scollegano: Android manda BECOMING_NOISY e noi mettiamo in pausa
        private BroadcastReceiver noisyReceiver;
        private PowerManager.WakeLock wakeLock;
        private WifiManager.WifiLock wifiLock;
        private Bitmap art;
        private String artUrl = "";
        private boolean fg = false;
        private MediaInfo current = new MediaInfo();
        private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());

        static void submit(Context ctx, MediaInfo info) {
            pending = info;
            MediaService s = instance;
            if (s != null) {
                s.apply(info);
                return;
            }
            if (!info.playing) {
                return; // niente notifica finche' la musica non parte
            }
            try {
                Intent i = new Intent(ctx, MediaService.class);
                if (Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(i);
                } else {
                    ctx.startService(i);
                }
            } catch (Exception e) {
                // app in background: Android non permette di avviare il servizio
            }
        }

        private static void send(String action, double pos) {
            NativeHttpPlugin p = NativeHttpPlugin.instanceRef;
            if (p != null) {
                p.emit(action, pos);
            }
        }

        @Override
        public void onCreate() {
            super.onCreate();
            instance = this;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Riproduzione", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                notificationManager().createNotificationChannel(ch);
            }
            // Se le cuffie si spengono / si scollegano, la musica non deve passare all'altoparlante del telefono:
            // pausa. Usiamo "pause" (non "ext_pause") cosi' non vale la regola che ignora le pause subito
            // dopo un cambio brano. La pausa e' idempotente: se e' gia' ferma non succede nulla.
            noisyReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent != null && android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                        send("pause", 0);
                    }
                }
            };
            try {
                registerReceiver(noisyReceiver, new IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            } catch (Exception ignored) {
                noisyReceiver = null;
            }
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sbixify:playback");
            wakeLock.setReferenceCounted(false);
            // A schermo spento il Wi-Fi puo' andare in risparmio e far saltare lo streaming: lo teniamo attivo mentre suona
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "sbixify:wifi");
                    wifiLock.setReferenceCounted(false);
                }
            } catch (Exception ignored) {
            }
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            String action = intent != null ? intent.getAction() : null;
            if (ACT_STOP.equals(action)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            if (ACT_COLD.equals(action)) {
                // App chiusa e play premuto dall'auto: tiene vivo il processo e riapre l'app, che poi fa partire il brano
                coldPlayAt = android.os.SystemClock.elapsedRealtime();
                showOverLock = true;
                try {
                    startFg(buildNotification(current));
                } catch (Exception ignored) {
                }
                try {
                    Intent open = new Intent(this, MainActivity.class);
                    open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(open);
                } catch (Exception ignored) {
                    // senza il permesso "Appari sopra altre app" Android puo' rifiutare
                }
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (MediaService.this) {
                            if (current != null && !current.playing && fg) {
                                stopForeground(false);
                                fg = false;
                            }
                        }
                    }
                }, 25000);
                return START_NOT_STICKY;
            }
            if (ACT_PLAY.equals(action)) {
                send("play", 0);
            } else if (ACT_PAUSE.equals(action)) {
                NativeHttpPlugin.pauseFromNotification();
                send("pause", 0);
            } else if (ACT_NEXT.equals(action)) {
                send("next", 0);
            } else if (ACT_PREV.equals(action)) {
                send("previous", 0);
            }
            MediaInfo p = pending;
            apply(p != null ? p : current);
            return START_NOT_STICKY;
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        @Override
        public void onTaskRemoved(Intent rootIntent) {
            stopSelf();
            super.onTaskRemoved(rootIntent);
        }

        @Override
        public void onDestroy() {
            instance = null;
            try {
                if (noisyReceiver != null) {
                    unregisterReceiver(noisyReceiver);
                    noisyReceiver = null;
                }
            } catch (Exception ignored) {
            }
            try {
                if (wakeLock != null && wakeLock.isHeld()) {
                    wakeLock.release();
                }
                if (wifiLock != null && wifiLock.isHeld()) {
                    wifiLock.release();
                }
            } catch (Exception ignored) {
            }
            super.onDestroy();
        }

        private NotificationManager notificationManager() {
            return (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        }

        synchronized void apply(MediaInfo info) {
            current = info;
            ensureArt(info.artwork);
            Notification n = buildNotification(info);
            if (info.playing) {
                startFg(n);
                if (!wakeLock.isHeld()) {
                    wakeLock.acquire(6L * 60L * 60L * 1000L);
                }
                if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
            } else {
                if (!fg) {
                    startFg(n); // dopo startForegroundService Android pretende comunque startForeground
                }
                stopForeground(false);
                fg = false;
                notificationManager().notify(NOTIF_ID, n);
                if (wakeLock.isHeld()) {
                    wakeLock.release();
                }
                if (wifiLock != null && wifiLock.isHeld()) {
                    wifiLock.release();
                }
            }
        }

        private void startFg(Notification n) {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
            fg = true;
        }

        private void ensureArt(final String url) {
            if (url == null || url.length() == 0) {
                art = null;
                artUrl = "";
                return;
            }
            if (url.equals(artUrl)) {
                return;
            }
            artUrl = url;
            art = null;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    HttpURLConnection c = null;
                    try {
                        c = (HttpURLConnection) new URL(url).openConnection();
                        c.setConnectTimeout(10000);
                        c.setReadTimeout(10000);
                        InputStream is = c.getInputStream();
                        Bitmap bmp = BitmapFactory.decodeStream(is);
                        is.close();
                        if (bmp != null && url.equals(artUrl)) {
                            art = bmp;
                            apply(current); // ridisegna la notifica con la copertina
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (c != null) {
                            c.disconnect();
                        }
                    }
                }
            }).start();
        }

        private PendingIntent servicePi(String action, int code) {
            Intent i = new Intent(this, MediaService.class);
            i.setAction(action);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            return PendingIntent.getService(this, code, i, flags);
        }

        private PendingIntent openAppPi() {
            Intent li = getPackageManager().getLaunchIntentForPackage(getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            return PendingIntent.getActivity(this, 0, li, flags);
        }

        private Notification buildNotification(MediaInfo info) {
            androidx.core.app.NotificationCompat.Builder b =
                    new androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID);
            b.setSmallIcon(android.R.drawable.stat_sys_headset)
                    .setContentTitle(info.title.length() > 0 ? info.title : "Sbixify")
                    .setContentText(info.artist)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setOngoing(info.playing)
                    .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(openAppPi())
                    .setDeleteIntent(servicePi(ACT_STOP, 5));
            if (art != null) {
                b.setLargeIcon(art);
            }
            b.addAction(android.R.drawable.ic_media_previous, "Precedente", servicePi(ACT_PREV, 1));
            if (info.playing) {
                b.addAction(android.R.drawable.ic_media_pause, "Pausa", servicePi(ACT_PAUSE, 2));
            } else {
                b.addAction(android.R.drawable.ic_media_play, "Riproduci", servicePi(ACT_PLAY, 2));
            }
            b.addAction(android.R.drawable.ic_media_next, "Successivo", servicePi(ACT_NEXT, 3));
            androidx.media3.session.MediaSession s3 = NativeHttpPlugin.m3;
            if (s3 != null) {
                b.setStyle(new androidx.media3.session.MediaStyleNotificationHelper.MediaStyle(s3)
                        .setShowActionsInCompactView(0, 1, 2));
            }
            return b.build();
        }
    }

    // ------------------------------------------------------------------ versione, aggiornamenti, file

    /** Versione installata: versionCode = ora della compilazione (vedi workflow), usata dal controllo aggiornamenti. */
    @PluginMethod
    public void getAppInfo(PluginCall call) {
        try {
            PackageInfo pi = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : (long) pi.versionCode;
            JSObject res = new JSObject();
            res.put("versionName", pi.versionName == null ? "" : pi.versionName);
            res.put("versionCode", code);
            call.resolve(res);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    /** Apre un indirizzo https nel browser di sistema (es. per scaricare il nuovo APK). */
    @PluginMethod
    public void openUrl(PluginCall call) {
        String url = call.getString("url");
        if (url == null || !url.startsWith("https://")) {
            call.reject("indirizzo non valido");
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    /**
     * Scarica il nuovo APK con il gestore download di Android (notifica con avanzamento, riprende da
     * solo se cade la rete). Parte solo quando l'utente preme "Scarica". A fine download Sbixify apre
     * direttamente l'installazione (se l'app e' aperta) oppure manda una sua notifica che la apre: la
     * notifica "di sistema" di fine download, per gli APK, su alcuni telefoni non faceva niente.
     * Serve il permesso REQUEST_INSTALL_PACKAGES (aggiunto da patch-manifest.js): la prima volta Android
     * chiede di consentire "Installa app sconosciute" a Sbixify, poi parte l'installazione.
     */
    @PluginMethod
    public void downloadUpdate(PluginCall call) {
        String url = call.getString("url");
        if (url == null || !url.startsWith("https://")) {
            call.reject("indirizzo non valido");
            return;
        }
        // Come Live-City-Wallpaper: scarica l'APK direttamente in una sessione PackageInstaller,
        // con percentuale, poi Android chiede una sola conferma di installazione.
        new Thread(() -> {
            PackageInstaller.Session session = null;
            try {
                Context ctx = getContext().getApplicationContext();
                PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(ctx.getPackageName());
                int sessionId = installer.createSession(params);
                session = installer.openSession(sessionId);
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "Sbixify-Updater");
                c.setRequestProperty("Accept", "application/octet-stream");
                if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
                long total = c.getContentLengthLong();
                try (InputStream in = c.getInputStream();
                     OutputStream out = session.openWrite("update.apk", 0, total > 0 ? total : -1L)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = 0;
                    int last = -1;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) Math.min(100, done * 100 / total);
                            if (pct != last) {
                                last = pct;
                                JSObject e = new JSObject();
                                e.put("percent", pct);
                                notifyListeners("updateProgress", e);
                            }
                        }
                    }
                    session.fsync(out);
                }
                c.disconnect();
                Intent result = new Intent(ctx, UpdateReceiver.class).setAction(UpdateReceiver.ACTION);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                session.commit(PendingIntent.getBroadcast(ctx, sessionId, result, flags).getIntentSender());
                call.resolve();
            } catch (Exception e) {
                if (session != null) {
                    try { session.abandon(); } catch (Exception ignored) {}
                }
                call.reject(e.getMessage() == null ? "aggiornamento fallito" : e.getMessage());
            } finally {
                if (session != null) session.close();
            }
        }, "sbixify-update").start();
    }

    private BroadcastReceiver updateReceiver;

    private void watchUpdateDownload(final DownloadManager dm, final long id) {
        final Context ctx = getContext();
        try {
            if (updateReceiver != null) {
                ctx.unregisterReceiver(updateReceiver);
            }
        } catch (Exception ignored) {
        }
        updateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                long got = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                if (got != id) {
                    return;
                }
                try {
                    c.unregisterReceiver(this);
                } catch (Exception ignored) {
                }
                updateReceiver = null;
                handleUpdateDownloaded(dm, id);
            }
        };
        IntentFilter f = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(updateReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            ctx.registerReceiver(updateReceiver, f);
        }
    }

    private void handleUpdateDownloaded(DownloadManager dm, long id) {
        Context ctx = getContext();
        boolean ok = false;
        Cursor c = null;
        try {
            c = dm.query(new DownloadManager.Query().setFilterById(id));
            if (c != null && c.moveToFirst()) {
                int st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                ok = (st == DownloadManager.STATUS_SUCCESSFUL);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        if (!ok) {
            postUpdateNotification("Aggiornamento non scaricato", "Riprova a scaricarlo dalle impostazioni di Sbixify", null);
            return;
        }
        Uri apk = null;
        try {
            apk = dm.getUriForDownloadedFile(id);
        } catch (Exception ignored) {
        }
        if (apk == null) {
            postUpdateNotification("Aggiornamento scaricato", "Aprilo dalla cartella Download per installarlo", null);
            return;
        }
        Intent inst = new Intent(Intent.ACTION_VIEW);
        inst.setDataAndType(apk, "application/vnd.android.package-archive");
        inst.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (appVisible) {
            try {
                ctx.startActivity(inst);
                return;
            } catch (Exception ignored) {
            }
        }
        // App non in primo piano: Android non permette di aprire una schermata da sola, quindi notifica.
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(ctx, 77, inst, flags);
        postUpdateNotification("Aggiornamento pronto", "Tocca per installare Sbixify", pi);
    }

    private void postUpdateNotification(String title, String text, PendingIntent pi) {
        try {
            Context ctx = getContext();
            if (cancelDownloadReceiver == null) {
                cancelDownloadReceiver = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) { downloadCancelled = true; }
                };
                IntentFilter filter = new IntentFilter(ACTION_CANCEL_DOWNLOAD);
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(cancelDownloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                else ctx.registerReceiver(cancelDownloadReceiver, filter);
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel("sbixify_update", "Aggiornamenti", NotificationManager.IMPORTANCE_HIGH));
                b = new Notification.Builder(ctx, "sbixify_update");
            } else {
                b = new Notification.Builder(ctx);
            }
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true);
            if (pi != null) {
                b.setContentIntent(pi);
            }
            nm.notify(7701, b.build());
        } catch (Exception ignored) {
        }
    }


    // ------------------------------------------------------------------ download MP3 (LAME)

    private static final boolean LAME_LOADED;
    static {
        boolean ok = false;
        try { System.loadLibrary("sbixifylame"); ok = true; } catch (Throwable ignored) {}
        LAME_LOADED = ok;
    }
    private native long lameInit(int sampleRate, int channels);
    private native byte[] lameEncode(long handle, short[] pcmInterleaved, int frames);
    private native byte[] lameFlush(long handle);
    private native void lameClose(long handle);

    private static final int DOWNLOAD_NOTIFICATION_ID = 90210;
    private static final String ACTION_CANCEL_DOWNLOAD = "it.sbixify.app.CANCEL_DOWNLOAD";
    private volatile boolean downloadCancelled = false;
    private BroadcastReceiver cancelDownloadReceiver;
    private int lastDownloadNotificationPercent = -2;
    private long lastDownloadNotificationAt = 0;

    /** Notifica di sistema con barra di avanzamento, come i download di Chrome. */
    @PluginMethod
    public void setDownloadNotification(PluginCall call) {
        // "ongoing" arriva dalla pagina solo all'avvio di un nuovo download
        if (Boolean.TRUE.equals(call.getBoolean("ongoing", false))) downloadCancelled = false;
        showDownloadNotification(call.getString("title", "Download"),
                call.getString("text", ""),
                call.getInt("percent", -1) < 0 ? -1 : call.getInt("percent", -1) * 10,
                Boolean.TRUE.equals(call.getBoolean("ongoing", false)));
        call.resolve();
    }

    private int lastDownloadNotificationBar = 0;
    private String lastDownloadNotificationText = "";

    private void showDownloadNotification(String title, String text, int percent, boolean ongoing) {
        showDownloadNotification(title, text, percent, percent, ongoing);
    }

    /** percent = avanzamento totale (numero in %), bar = avanzamento della canzone (barra), in millesimi. */
    private synchronized void showDownloadNotification(String title, String text, int percent, int bar, boolean ongoing) {
        try {
            long now = System.currentTimeMillis();
            // Android scarta gli aggiornamenti troppo fitti (circa 5 al secondo): la barra si blocca.
            long wait = 350 - (now - lastDownloadNotificationAt);
            if (ongoing) {
                if (wait > 0) {
                    if (bar < 1000) return;
                    Thread.sleep(wait); // la barra piena di fine canzone si deve vedere
                }
                // la barra riparte da zero solo quando cambia canzone
                if (text.equals(lastDownloadNotificationText)) bar = Math.max(bar, lastDownloadNotificationBar);
                lastDownloadNotificationText = text;
                lastDownloadNotificationBar = bar;
                percent = Math.max(percent, lastDownloadNotificationPercent); // mai all'indietro
                lastDownloadNotificationPercent = percent;
            } else {
                if (wait > 0) Thread.sleep(wait); // il messaggio finale non deve essere scartato
                lastDownloadNotificationPercent = -2;
                lastDownloadNotificationText = "";
            }
            lastDownloadNotificationAt = System.currentTimeMillis();
            Context ctx = getContext();
            if (cancelDownloadReceiver == null) {
                cancelDownloadReceiver = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) { downloadCancelled = true; }
                };
                IntentFilter filter = new IntentFilter(ACTION_CANCEL_DOWNLOAD);
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(cancelDownloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                else ctx.registerReceiver(cancelDownloadReceiver, filter);
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        "sbixify_download", "Download MP3", NotificationManager.IMPORTANCE_LOW));
                b = new Notification.Builder(ctx, "sbixify_download");
            } else {
                b = new Notification.Builder(ctx);
            }
            Intent open = new Intent(ctx, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            b.setSmallIcon(ongoing ? android.R.drawable.stat_sys_download
                            : android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(PendingIntent.getActivity(ctx, 90210, open, flags))
                    .setOnlyAlertOnce(true)
                    .setOngoing(ongoing)
                    .setAutoCancel(!ongoing);
            if (percent >= 0) {
                b.setProgress(1000, Math.max(0, Math.min(1000, bar)), false);
                if (ongoing) b.setSubText(Math.min(100, percent / 10) + "%");
            }
            if (ongoing) {
                Intent cancel = new Intent(ACTION_CANCEL_DOWNLOAD).setPackage(ctx.getPackageName());
                b.addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Annulla",
                        PendingIntent.getBroadcast(ctx, 90211, cancel, flags)).build());
            }
            if (ongoing && Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            Notification n = b.build();
            DownloadService.update(ctx, n, ongoing);
            nm.notify(DOWNLOAD_NOTIFICATION_ID, n);
        } catch (Exception ignored) {
        }
    }

    /**
     * Scarica la traccia audio gia' risolta dalla pagina, la decodifica sul telefono
     * (MediaCodec: AAC/Opus -> PCM) e la codifica in MP3 VBR qualita' massima con LAME,
     * con tag ID3 (titolo, artista, album, copertina) in Download/Musica[/cartella].
     */
    @PluginMethod
    public void downloadMp3(final PluginCall call) {
        final String url = call.getString("url", "");
        if (!url.startsWith("https://")) { call.reject("indirizzo audio non valido"); return; }
        if (!LAME_LOADED) { call.reject("motore MP3 non disponibile in questa build"); return; }
        final String userAgent = call.getString("userAgent", "Mozilla/5.0");
        final String title = call.getString("title", "Senza titolo");
        final String artist = call.getString("artist", "");
        final String album = call.getString("album", "");
        final String artwork = call.getString("artwork", "");
        final String folder = call.getString("folder", "");
        final int trackNumber = call.getInt("trackNumber", 0);
        final String notificationTitle = call.getString("notificationTitle", "Scarico canzone");
        final String notificationText = call.getString("notificationText", title);
        final double progressBase = Math.max(0, Math.min(100, call.getDouble("progressBase", 0.0)));
        final double progressSpan = Math.max(0.1, Math.min(100, call.getDouble("progressSpan", 100.0)));
        // Annulla premuto tra una canzone e l'altra: non ripartire
        if (downloadCancelled) { call.reject("Download annullato"); return; }
        new Thread(() -> {
            File source = null;
            try {
                source = File.createTempFile("sbixify-audio-", ".tmp", getContext().getCacheDir());
                downloadAudioSource(url, userAgent, source, pct ->
                        showDownloadNotification(notificationTitle, notificationText,
                                (int) Math.round((progressBase + progressSpan * pct * 0.6 / 100.0) * 10),
                                pct * 6, true));
                String filename = mp3Filename(artist, title);
                saveMp3ToDownloads(source, filename, folder, title, artist, album, artwork, trackNumber, pct ->
                        showDownloadNotification(notificationTitle, notificationText,
                                (int) Math.round((progressBase + progressSpan * (60 + pct * 0.39) / 100.0) * 10),
                                600 + pct * 39 / 10, true));
                showDownloadNotification(notificationTitle, notificationText,
                        (int) Math.round((progressBase + progressSpan) * 10), 1000, true);
                JSObject res = new JSObject();
                res.put("filename", filename);
                res.put("folder", folder == null || folder.isEmpty() ? "Download/Musica" : "Download/Musica/" + safePathPart(folder));
                call.resolve(res);
            } catch (Exception e) {
                call.reject(e.getMessage() == null ? "download MP3 fallito" : e.getMessage());
            } finally {
                if (source != null) { try { source.delete(); } catch (Exception ignored) {} }
            }
        }, "sbixify-mp3-download").start();
    }

    private void downloadAudioSource(String url, String userAgent, File out, Consumer<Integer> progress) throws IOException {
        long total = -1;
        long offset = 0;
        try (FileOutputStream fos = new FileOutputStream(out)) {
            while (total < 0 || offset < total) {
                long end = offset + CHUNK - 1;
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", userAgent);
                c.setRequestProperty("Range", "bytes=" + offset + "-" + end);
                int status = c.getResponseCode();
                if (status == 200) {
                    try (InputStream in = c.getInputStream()) { copyStream(in, fos); }
                    c.disconnect();
                    break;
                }
                if (status != 206) { c.disconnect(); throw new IOException("download audio HTTP " + status); }
                String range = c.getHeaderField("Content-Range");
                if (range != null && range.contains("/")) {
                    try { total = Long.parseLong(range.substring(range.lastIndexOf('/') + 1).trim()); } catch (Exception ignored) {}
                }
                long written;
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    written = 0;
                    while ((n = in.read(buf)) != -1) {
                        if (downloadCancelled) throw new IOException("Download annullato");
                        fos.write(buf, 0, n);
                        written += n;
                        if (progress != null && total > 0) progress.accept((int) Math.min(100, (offset + written) * 100 / total));
                    }
                }
                c.disconnect();
                if (downloadCancelled) throw new IOException("Download annullato");
                if (written <= 0) break;
                offset += written;
                if (total < 0 && written < CHUNK) break;
            }
        }
        if (out.length() < 1024) throw new IOException("traccia audio vuota o non scaricabile");
    }

    private long copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) { out.write(buf, 0, n); total += n; }
        return total;
    }

    private String safePathPart(String value) {
        String v = value == null ? "" : value.replaceAll("[\\\\/:*?\"<>|]", " ").replaceAll("\\s+", " ").trim();
        if (v.length() > 80) v = v.substring(0, 80).trim();
        return v.isEmpty() ? "Playlist" : v;
    }

    private String mp3Filename(String artist, String title) {
        String base = (artist == null || artist.trim().isEmpty() ? title : artist.trim() + " - " + title.trim());
        base = base.replaceAll("[\\\\/:*?\"<>|]", " ").replaceAll("\\s+", " ").trim();
        if (base.length() > 120) base = base.substring(0, 120).trim();
        if (base.isEmpty()) base = "Canzone";
        return base + ".mp3";
    }

    private void saveMp3ToDownloads(File source, String filename, String folder, String title,
                                    String artist, String album, String artwork, int trackNumber,
                                    Consumer<Integer> progress) throws IOException {
        String relative = Environment.DIRECTORY_DOWNLOADS + "/Musica" +
                (folder == null || folder.trim().isEmpty() ? "" : "/" + safePathPart(folder));
        Uri itemUri = null;
        OutputStream out = null;
        File legacyFile = null;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, relative);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                ContentResolver cr = getContext().getContentResolver();
                itemUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (itemUri == null) throw new IOException("impossibile creare il file MP3 in Download");
                out = cr.openOutputStream(itemUri);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "Musica" + (folder == null || folder.trim().isEmpty() ? "" : "/" + safePathPart(folder)));
                if (!dir.exists()) dir.mkdirs();
                legacyFile = new File(dir, filename);
                out = new FileOutputStream(legacyFile);
            }
            if (out == null) throw new IOException("impossibile scrivere il file MP3");
            try (BufferedOutputStream bos = new BufferedOutputStream(out)) {
                writeId3(bos, title, artist, album, artwork, trackNumber);
                transcodeToMp3(source, bos, progress);
            }
            out = null;
            if (itemUri != null && Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContext().getContentResolver().update(itemUri, done, null, null);
            }
        } catch (IOException | RuntimeException e) {
            try { if (out != null) out.close(); } catch (Exception ignored) {}
            try { if (itemUri != null) getContext().getContentResolver().delete(itemUri, null, null); } catch (Exception ignored) {}
            try { if (legacyFile != null) legacyFile.delete(); } catch (Exception ignored) {}
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(String.valueOf(e.getMessage()));
        }
    }

    private void transcodeToMp3(File source, OutputStream out, Consumer<Integer> progress) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        long lame = 0;
        try {
            extractor.setDataSource(source.getAbsolutePath());
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; format = f; break; }
            }
            if (track < 0 || format == null) throw new IOException("nessuna traccia audio nel file scaricato");
            extractor.selectTrack(track);
            String mime = format.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int pcmEncoding = 2; // PCM 16 bit
            long framesWritten = 0;
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
            if (durationUs <= 0) {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(source.getAbsolutePath());
                    String d = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) durationUs = Long.parseLong(d) * 1000L;
                } catch (Exception ignored) {
                } finally {
                    try { retriever.release(); } catch (Exception ignored) {}
                }
            }
            int lastProgress = -1;
            while (!outputDone) {
                    if (downloadCancelled) throw new IOException("Download annullato");
                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(10000);
                    if (inIndex >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIndex);
                        int size = in == null ? -1 : extractor.readSampleData(in, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long sampleTime = extractor.getSampleTime();
                            codec.queueInputBuffer(inIndex, 0, size, sampleTime, 0);
                            extractor.advance();
                        }
                    }
                }
                int outIndex = codec.dequeueOutputBuffer(info, 10000);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (of.containsKey("pcm-encoding")) pcmEncoding = of.getInteger("pcm-encoding");
                } else if (outIndex >= 0) {
                    ByteBuffer buffer = codec.getOutputBuffer(outIndex);
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        buffer.order(ByteOrder.LITTLE_ENDIAN);
                        int bytesPerSample = pcmEncoding == 4 ? 4 : 2;
                        int frames = info.size / (bytesPerSample * Math.max(1, channels));
                        if (frames > 0) {
                            if (lame == 0) {
                                lame = lameInit(sampleRate, channels);
                                if (lame == 0) throw new IOException("inizializzazione LAME fallita");
                            }
                            short[] pcm = new short[frames * channels];
                            for (int i = 0; i < pcm.length; i++) {
                                if (pcmEncoding == 4) {
                                    float f = buffer.getFloat();
                                    f = Math.max(-1f, Math.min(1f, f));
                                    pcm[i] = (short) Math.round(f * 32767f);
                                } else {
                                    pcm[i] = buffer.getShort();
                                }
                            }
                            byte[] mp3 = lameEncode(lame, pcm, frames);
                            if (mp3 == null) throw new IOException("codifica MP3 fallita");
                            if (mp3.length > 0) out.write(mp3);
                            framesWritten += frames;
                            if (progress != null && durationUs > 0 && sampleRate > 0) {
                                int pct = (int) Math.min(100, framesWritten * 1000000L * 100 / (durationUs * sampleRate));
                                if (pct != lastProgress) { lastProgress = pct; progress.accept(pct); }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                }
            }
            if (lame != 0) {
                byte[] tail = lameFlush(lame);
                if (tail != null && tail.length > 0) out.write(tail);
            }
            if (framesWritten <= 0) throw new IOException("decodifica audio senza campioni");
        } finally {
            if (lame != 0) { try { lameClose(lame); } catch (Throwable ignored) {} }
            if (codec != null) { try { codec.stop(); } catch (Exception ignored) {} try { codec.release(); } catch (Exception ignored) {} }
            extractor.release();
        }
    }

    private void writeId3(OutputStream out, String title, String artist, String album,
                          String artwork, int trackNumber) throws IOException {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        writeTextFrame(frames, "TIT2", title);
        writeTextFrame(frames, "TPE1", artist);
        writeTextFrame(frames, "TALB", album);
        if (trackNumber > 0) writeTextFrame(frames, "TRCK", String.valueOf(trackNumber));
        byte[] cover = downloadCover(artwork);
        if (cover != null && cover.length > 0) {
            String mime = cover.length > 3 && (cover[0] & 0xff) == 0x89 && cover[1] == 'P' ? "image/png" : "image/jpeg";
            ByteArrayOutputStream apic = new ByteArrayOutputStream();
            apic.write(0);
            apic.write(mime.getBytes(StandardCharsets.ISO_8859_1));
            apic.write(0);
            apic.write(3); // copertina frontale
            apic.write(0); // descrizione vuota
            apic.write(cover);
            writeFrame(frames, "APIC", apic.toByteArray());
        }
        byte[] body = frames.toByteArray();
        out.write(new byte[]{'I', 'D', '3', 3, 0, 0,
                (byte) ((body.length >> 21) & 0x7f), (byte) ((body.length >> 14) & 0x7f),
                (byte) ((body.length >> 7) & 0x7f), (byte) (body.length & 0x7f)});
        out.write(body);
    }

    private void writeTextFrame(ByteArrayOutputStream frames, String id, String value) throws IOException {
        if (value == null || value.trim().isEmpty()) return;
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.write(1); // UTF-16 con BOM
        data.write(0xff); data.write(0xfe);
        data.write(value.trim().getBytes(StandardCharsets.UTF_16LE));
        writeFrame(frames, id, data.toByteArray());
    }

    private void writeFrame(ByteArrayOutputStream frames, String id, byte[] data) throws IOException {
        frames.write(id.getBytes(StandardCharsets.ISO_8859_1));
        frames.write((data.length >> 24) & 0xff);
        frames.write((data.length >> 16) & 0xff);
        frames.write((data.length >> 8) & 0xff);
        frames.write(data.length & 0xff);
        frames.write(0); frames.write(0);
        frames.write(data);
    }

    private byte[] downloadCover(String artwork) {
        if (artwork == null || !artwork.startsWith("http")) return null;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(artwork).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 5 * 1024 * 1024) return null;
                }
                return bos.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Salva un file di testo (il backup) nella cartella pubblica Download. */
    @PluginMethod
    public void saveBackupFile(PluginCall call) {
        String name = call.getString("filename", "Sbixify-backup.json");
        String content = call.getString("content", "");
        try {
            name = name.replaceAll("[^A-Za-z0-9._-]", "_");
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                ContentResolver cr = getContext().getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) {
                    throw new IOException("impossibile creare il file");
                }
                OutputStream os = cr.openOutputStream(uri);
                if (os == null) {
                    throw new IOException("impossibile scrivere il file");
                }
                os.write(bytes);
                os.close();
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                dir.mkdirs();
                FileOutputStream fo = new FileOutputStream(new File(dir, name));
                fo.write(bytes);
                fo.close();
            }
            JSObject res = new JSObject();
            res.put("filename", name);
            call.resolve(res);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ risparmio batteria

    /** Android puo' fermare la musica a schermo spento o in background se l'app e' soggetta al risparmio batteria. */
    @PluginMethod
    public void getBatteryStatus(PluginCall call) {
        try {
            boolean ignoring = false;
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
                ignoring = pm.isIgnoringBatteryOptimizations(getContext().getPackageName());
            }
            JSObject res = new JSObject();
            res.put("ignoring", ignoring);
            call.resolve(res);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    /** Apre la richiesta di sistema per escludere Sbixify dal risparmio batteria (se non lo e' gia'). */
    @PluginMethod
    public void requestBatteryExemption(PluginCall call) {
        try {
            String pkg = getContext().getPackageName();
            boolean ignoring = false;
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
                ignoring = pm.isIgnoringBatteryOptimizations(pkg);
                if (!ignoring) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + pkg));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    getContext().startActivity(i);
                }
            }
            JSObject res = new JSObject();
            res.put("ignoring", ignoring);
            call.resolve(res);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ uscita

    /** Chiude l'app: ferma il servizio (e quindi la notifica) e termina l'attivita'. */
    @PluginMethod
    public void exitApp(PluginCall call) {
        try {
            releaseExo();
            getContext().stopService(new Intent(getContext(), MediaService.class));
            call.resolve();
            getActivity().runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    getActivity().finishAndRemoveTask();
                }
            });
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ schermata testi (modalita' auto)

    /**
     * landscape: blocca davvero lo schermo in orizzontale (anche con la rotazione automatica spenta,
     * perche' usa il sensore); false torna al comportamento normale.
     * keepOn: lo schermo non si spegne finche' e' attivo.
     */
    @PluginMethod
    public void setScreenMode(final PluginCall call) {
        final boolean landscape = Boolean.TRUE.equals(call.getBoolean("landscape", false));
        final boolean keepOn = Boolean.TRUE.equals(call.getBoolean("keepOn", false));
        getActivity().runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    getActivity().setRequestedOrientation(landscape
                            ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                    keepAwakeLyrics = keepOn;
                    applyKeepAwake();
                    call.resolve();
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()));
                }
            }
        });
    }

    // Schermo sempre acceso: due motivi indipendenti (schermata testi / interfaccia orizzontale).
    // Il flag resta attivo finche' almeno uno dei due lo richiede.
    private static boolean keepAwakeLyrics = false;
    private static boolean keepAwakeLandscape = false;

    private void applyKeepAwake() {
        Window w = getActivity().getWindow();
        if (keepAwakeLyrics || keepAwakeLandscape) {
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /** Schermo sempre acceso mentre il telefono e' in orizzontale (lo chiama la pagina al cambio di orientamento). */
    @PluginMethod
    public void setKeepAwake(final PluginCall call) {
        final boolean on = Boolean.TRUE.equals(call.getBoolean("on", false));
        getActivity().runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    keepAwakeLandscape = on;
                    applyKeepAwake();
                    call.resolve();
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()));
                }
            }
        });
    }

    /**
     * Di quanti dp il foro della fotocamera (o il notch) invade lo schermo da sinistra e da destra,
     * nell'orientamento attuale. Serve alla schermata testi per non scrivere sotto la fotocamera.
     */
    @PluginMethod
    public void getCutoutInsets(final PluginCall call) {
        getActivity().runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    float density = getContext().getResources().getDisplayMetrics().density;
                    int left = 0;
                    int right = 0;
                    if (Build.VERSION.SDK_INT >= 28) {
                        WindowInsets wi = getActivity().getWindow().getDecorView().getRootWindowInsets();
                        if (wi != null) {
                            DisplayCutout dc = wi.getDisplayCutout();
                            if (dc != null) {
                                left = dc.getSafeInsetLeft();
                                right = dc.getSafeInsetRight();
                            }
                        }
                    }
                    JSObject res = new JSObject();
                    res.put("left", Math.round(left / density));
                    res.put("right", Math.round(right / density));
                    call.resolve(res);
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()));
                }
            }
        });
    }

    // ------------------------------------------------------------------ barre di sistema

    private boolean wantDarkStatusIcons = false;
    private boolean wantDarkNavIcons = false;
    private boolean barsGuardInstalled = false;

    private void enforceBarIcons() {
        if (getActivity() == null) return;
        Window w = getActivity().getWindow();
        androidx.core.view.WindowInsetsControllerCompat c =
                androidx.core.view.WindowCompat.getInsetsController(w, w.getDecorView());
        if (c.isAppearanceLightStatusBars() != wantDarkStatusIcons) c.setAppearanceLightStatusBars(wantDarkStatusIcons);
        if (c.isAppearanceLightNavigationBars() != wantDarkNavIcons) c.setAppearanceLightNavigationBars(wantDarkNavIcons);
    }

    @PluginMethod
    public void setBarColors(final PluginCall call) {
        final String colorStr = call.getString("color");
        if (colorStr == null) {
            call.reject("color mancante");
            return;
        }
        final int color;
        try {
            color = Color.parseColor(colorStr);
        } catch (Exception e) {
            call.reject("colore non valido");
            return;
        }
        getActivity().runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    Window w = getActivity().getWindow();
                    w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                    // Barra di stato sempre trasparente (cover fino in cima nella Now Playing);
                    // solo la barra di navigazione prende il colore dell'app.
                    w.setStatusBarColor(Color.TRANSPARENT);
                    w.setNavigationBarColor(color);

                    double lum = (0.299 * Color.red(color) + 0.587 * Color.green(color)
                            + 0.114 * Color.blue(color)) / 255.0;
                    Boolean lightIcons = call.getBoolean("lightIcons");
                    boolean light = lightIcons != null ? lightIcons : lum > 0.6;
                    wantDarkStatusIcons = light;
                    wantDarkNavIcons = lum > 0.6;
                    View decor = w.getDecorView();
                    if (!barsGuardInstalled) {
                        barsGuardInstalled = true;
                        // Se il sistema o la WebView cambiano le icone, al ridisegno si ripristinano.
                        decor.getViewTreeObserver().addOnPreDrawListener(() -> {
                            enforceBarIcons();
                            return true;
                        });
                    }
                    enforceBarIcons();
                    decor.invalidate();
                    call.resolve();
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()));
                }
            }
        });
    }
}
