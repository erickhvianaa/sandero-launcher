package br.com.sandero.multisense;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import java.io.File;
import java.io.FileOutputStream;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebResourceResponse;
import android.webkit.WebViewClient;
import java.io.FileInputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;

public class MainActivity extends Activity {
    private static final int PICK_LOGO = 7, PICK_SOUND = 8;
    private WebView web;
    private Obd obd;
    private volatile Location last;
    private volatile long lastAt;
    private volatile String appsJson = "";
    private MediaPlayer chime;
    private boolean immersive = true;
    private long offAt;
    private volatile float trip;
    private Location tripFrom;
    private String coverFor = "";
    private volatile Bitmap onlineCover;
    private volatile String onlineFor = "";
    private volatile long coverRetryAt;

    /** Quando a tela volta depois de um tempo apagada (carro ligado de novo), dá as boas-vindas. */
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                offAt = SystemClock.elapsedRealtime();
                web.evaluateJavascript("sleep()", null);
            } else {
                boolean again = offAt > 0 && SystemClock.elapsedRealtime() - offAt > 20000;
                web.evaluateJavascript(again ? "welcome()" : "wake()", null);
            }
        }
    };

    private final LocationListener gps = new LocationListener() {
        public void onLocationChanged(Location l) {
            last = l;
            lastAt = SystemClock.elapsedRealtime();
            // distância do trajeto: ignora leituras imprecisas e o "passeio" do GPS com o carro parado
            if (!l.hasAccuracy() || l.getAccuracy() > 25) return;
            if (tripFrom == null) {
                tripFrom = l;
            } else if (l.getSpeed() > 2) {
                trip += tripFrom.distanceTo(l);
                tripFrom = l;
            } else {
                tripFrom = l;
            }
        }

        public void onStatusChanged(String p, int s, Bundle e) {
        }

        public void onProviderEnabled(String p) {
        }

        public void onProviderDisabled(String p) {
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setTextZoom(100); // a fonte grande do Android não pode desmontar o desenho
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            @SuppressWarnings("deprecation")
            public WebResourceResponse shouldInterceptRequest(WebView v, String url) {
                return url.startsWith("https://tile.openstreetmap.org/") ? tile(url) : null;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Car");
        setContentView(web);
        keepSounds();
        web.loadUrl("file:///android_asset/index.html");
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 1);
        } else {
            startGps();
        }
        SharedPreferences p = prefs();
        // o que é pesado espera a animação de boas-vindas terminar
        final String mode = p.getString("obd_mode", "auto"), addr = p.getString("obd_addr", "");
        web.postDelayed(new Runnable() {
            public void run() {
                startObd(mode, addr);
                loadApps();
            }
        }, 9000);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screen, f);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("ms", MODE_PRIVATE);
    }

    private synchronized void startObd(String mode, String addr) {
        if (obd != null) obd.stop();
        obd = new Obd(this, mode, addr);
        if (!"off".equals(mode)) new Thread(obd, "obd").start();
    }

    /** Monta a lista de aplicativos em segundo plano para a tela abrir na hora. */
    private void loadApps() {
        new Thread(new Runnable() {
            public void run() {
                JSONArray out = new JSONArray();
                PackageManager pm = getPackageManager();
                List<ResolveInfo> list = pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
                java.util.Collections.sort(list, new ResolveInfo.DisplayNameComparator(pm));
                for (ResolveInfo r : list) {
                    if (r.activityInfo.packageName.equals(getPackageName())) continue;
                    try {
                        Drawable d = r.loadIcon(pm);
                        Bitmap b = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888);
                        d.setBounds(0, 0, 80, 80);
                        d.draw(new Canvas(b));
                        out.put(new JSONObject().put("name", r.loadLabel(pm).toString()).put("pkg", r.activityInfo.packageName).put("icon", png(b)));
                    } catch (Exception ignored) {
                    }
                }
                appsJson = out.toString();
            }
        }, "apps").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!appsJson.isEmpty()) loadApps();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        startGps();
    }

    private void startGps() {
        try {
            LocationManager m = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 800, 0, gps);
            last = m.getLastKnownLocation(LocationManager.GPS_PROVIDER);
        } catch (SecurityException | IllegalArgumentException ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        if (obd != null) obd.stop();
        try {
            unregisterReceiver(screen);
        } catch (Exception ignored) {
        }
        try {
            ((LocationManager) getSystemService(Context.LOCATION_SERVICE)).removeUpdates(gps);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) applyImmersive();
    }

    private void applyImmersive() {
        getWindow().getDecorView().setSystemUiVisibility(!immersive ? 0 : View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("go('home')", null);
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (Intent.ACTION_MAIN.equals(i.getAction())) web.evaluateJavascript("go('home')", null);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        try (InputStream in = getContentResolver().openInputStream(data.getData())) {
            if (req == PICK_SOUND) {
                try (FileOutputStream o = new FileOutputStream(new File(getFilesDir(), "welcome.custom"))) {
                    byte[] buf = new byte[8192];
                    for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                }
                playWelcome(0.8f, "own");
                web.evaluateJavascript("set('som','own')", null);
                return;
            }
            Bitmap bm = BitmapFactory.decodeStream(in);
            if (bm == null) return;
            int w = Math.min(640, bm.getWidth());
            Bitmap small = Bitmap.createScaledBitmap(bm, w, Math.max(1, bm.getHeight() * w / bm.getWidth()), true);
            web.evaluateJavascript("set('logo','" + png(small) + "')", null);
        } catch (Exception ignored) {
        }
    }

    /** Toca o som escolhido ("1", "2" ou "own") e devolve a duração em ms (0 se não houver). */
    private synchronized int playWelcome(float volume, String which) {
        try {
            if (chime != null) chime.release();
            chime = null;
            File f = soundFile(which);
            if (!f.exists()) return 0;
            chime = new MediaPlayer();
            chime.setDataSource(f.getAbsolutePath());
            chime.setVolume(volume, volume);
            chime.prepare();
            chime.start();
            return chime.getDuration();
        } catch (Exception e) {
            return 0;
        }
    }

    private File soundFile(String which) {
        return new File(getFilesDir(), "own".equals(which) ? "welcome.custom" : "som" + which + ".mp3");
    }

    /** Sons que vêm no APK ficam guardados no aparelho e continuam lá depois de atualizar. */
    private void keepSounds() {
        for (String n : new String[]{"som1.mp3", "som2.mp3"}) {
            File f = new File(getFilesDir(), n);
            try (InputStream in = getAssets().open(n)) {
                if (f.length() == in.available()) continue;
                FileOutputStream o = new FileOutputStream(f);
                byte[] buf = new byte[8192];
                for (int r; (r = in.read(buf)) > 0; ) o.write(buf, 0, r);
                o.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void pick(int code, String type) {
        try {
            startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType(type), code);
        } catch (Exception e) {
            runOnUiThread(new Runnable() {
                public void run() {
                    android.widget.Toast.makeText(MainActivity.this, "Sem seletor de arquivos nesta multimídia", android.widget.Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    private static String png(Bitmap b) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, o);
        return "data:image/png;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
    }

    private MediaController player() {
        try {
            MediaSessionManager m = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            List<MediaController> list = m.getActiveSessions(new ComponentName(this, MediaListener.class));
            for (MediaController c : list) {
                PlaybackState s = c.getPlaybackState();
                if (s != null && s.getState() == PlaybackState.STATE_PLAYING) return c;
            }
            return list.isEmpty() ? null : list.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    /** Capa enviada pelo player. O desenho genérico com fundo transparente não conta. */
    private static Bitmap playerCover(MediaMetadata md) {
        for (String k : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            Bitmap b = md.getBitmap(k);
            if (b == null || b.getWidth() < 100) continue;
            int x = b.getWidth() - 2, y = b.getHeight() - 2;
            if (b.hasAlpha() && ((b.getPixel(1, 1) >>> 24) < 250 || (b.getPixel(x, y) >>> 24) < 250)) continue;
            return b;
        }
        return null;
    }

    private synchronized void findCover(final String key, final String title, final String artist) {
        if (title == null || title.length() == 0) return;
        if (key.equals(coverFor) && (coverRetryAt == 0 || SystemClock.elapsedRealtime() < coverRetryAt)) return;
        coverFor = key;
        coverRetryAt = 0;
        new Thread(new Runnable() {
            public void run() {
                try {
                    Bitmap b = Online.cover(title, artist);
                    if (b != null) {
                        onlineCover = b;
                        onlineFor = key;
                    }
                } catch (Exception offline) {
                    coverRetryAt = SystemClock.elapsedRealtime() + 30000;
                }
            }
        }, "cover").start();
    }

    /** -1 desligado, 0 ligado sem rede, 1 a 3 força do sinal. */
    private int wifi() {
        try {
            android.net.wifi.WifiManager w = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (!w.isWifiEnabled()) return -1;
            android.net.ConnectivityManager c = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.NetworkInfo n = c.getNetworkInfo(android.net.ConnectivityManager.TYPE_WIFI);
            if (n == null || !n.isConnected()) return 0;
            return 1 + android.net.wifi.WifiManager.calculateSignalLevel(w.getConnectionInfo().getRssi(), 3);
        } catch (Exception e) {
            return -1;
        }
    }

    /** 0 desligado, 1 ligado, 2 com aparelho conectado. */
    private int bluetooth() {
        try {
            android.bluetooth.BluetoothAdapter a = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (a == null || !a.isEnabled()) return 0;
            // 11 e 16 são os perfis usados quando a multimídia recebe o áudio do celular
            for (int profile : new int[]{1, 2, 11, 16}) {
                if (a.getProfileConnectionState(profile) == android.bluetooth.BluetoothProfile.STATE_CONNECTED) return 2;
            }
            return 1;
        } catch (Exception e) {
            return 0;
        }
    }

    private boolean canListen() {
        String on = android.provider.Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return on != null && on.contains(getPackageName() + "/");
    }

    private void reply(final String fn, final String json) {
        runOnUiThread(new Runnable() {
            public void run() {
                web.evaluateJavascript(fn + "(" + json + ")", null);
            }
        });
    }

    private WebResourceResponse tile(String url) {
        try {
            File dir = new File(getCacheDir(), "tiles");
            dir.mkdirs();
            File f = new File(dir, url.substring(url.indexOf(".org/") + 5).replace('/', '_'));
            if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 14L * 86400000L) {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestProperty("User-Agent", "SanderoMultiSense/0.3 (+https://github.com/erickhvianaa/sandero-launcher)");
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                if (c.getResponseCode() == 200) {
                    File tmp = new File(f.getPath() + ".tmp");
                    try (InputStream in = c.getInputStream(); FileOutputStream o = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[8192];
                        for (int r; (r = in.read(buf)) > 0; ) o.write(buf, 0, r);
                    }
                    tmp.renameTo(f);
                }
                c.disconnect();
            }
            return f.exists() ? new WebResourceResponse("image/png", null, new FileInputStream(f)) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void open(Intent i) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            android.widget.Toast.makeText(this, "Não disponível nesta multimídia", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    class Bridge {
        @JavascriptInterface
        public String state() {
            JSONObject o = new JSONObject();
            try {
                Location l = last;
                Obd ob = obd;
                o.put("speed", ob == null ? -1 : ob.speed);
                o.put("rpm", ob == null ? -1 : ob.rpm);
                o.put("volts", ob == null ? -1 : ob.volts);
                o.put("moving", l != null && l.getSpeed() > 2 && SystemClock.elapsedRealtime() - lastAt < 4000);
                o.put("trip", Math.round(trip));
                o.put("wifi", wifi());
                o.put("bt", bluetooth());
                o.put("listen", canListen());
                if (MediaListener.nav != null) o.put("nav", MediaListener.nav);
                o.put("temp", ob == null ? -999 : ob.temp);
                o.put("fuel", ob == null ? -1 : ob.fuel);
                o.put("obd", ob == null ? "iniciando" : ob.status);
                if (l != null) {
                    o.put("lat", l.getLatitude());
                    o.put("lon", l.getLongitude());
                    if (l.hasBearing() && l.getSpeed() > 1) o.put("bearing", l.getBearing());
                }
                MediaController c = player();
                if (c != null) {
                    MediaMetadata md = c.getMetadata();
                    PlaybackState s = c.getPlaybackState();
                    boolean playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
                    o.put("playing", playing);
                    if (md != null) {
                        String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                        String artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
                        o.put("title", title);
                        o.put("artist", artist);
                        long dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                        long pos = s == null ? 0 : s.getPosition();
                        if (playing) pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
                        o.put("dur", dur);
                        o.put("pos", Math.max(0, Math.min(pos, dur)));
                        String key = title + "|" + artist;
                        boolean own = playerCover(md) != null;
                        if (!own) findCover(key, title, artist);
                        o.put("artKey", key + "|" + own + "|" + key.equals(onlineFor));
                    }
                }
            } catch (Exception ignored) {
            }
            return o.toString();
        }

        @JavascriptInterface
        public synchronized String art() {
            MediaController c = player();
            MediaMetadata md = c == null ? null : c.getMetadata();
            if (md == null) return "";
            Bitmap b = playerCover(md);
            String key = md.getString(MediaMetadata.METADATA_KEY_TITLE) + "|" + md.getString(MediaMetadata.METADATA_KEY_ARTIST);
            if (b == null && key.equals(onlineFor)) b = onlineCover;
            if (b == null) return "";
            return png(Bitmap.createScaledBitmap(b, 420, 420, true));
        }

        @JavascriptInterface
        public void media(String cmd) {
            MediaController c = player();
            int key = "next".equals(cmd) ? KeyEvent.KEYCODE_MEDIA_NEXT
                    : "prev".equals(cmd) ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            if (c != null) {
                c.dispatchMediaButtonEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
                c.dispatchMediaButtonEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
            } else {
                AudioManager a = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                a.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
                a.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
            }
        }

        @JavascriptInterface
        public void search(final String q) {
            new Thread(new Runnable() {
                public void run() {
                    Location l = last;
                    try {
                        reply("found", Online.search(q, l == null ? 0 : l.getLatitude(), l == null ? 0 : l.getLongitude()));
                    } catch (Exception e) {
                        reply("found", "null");
                    }
                }
            }, "search").start();
        }

        @JavascriptInterface
        public void route(final double toLat, final double toLon) {
            final Location l = last;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        reply("routed", l == null ? "null" : Online.route(l.getLatitude(), l.getLongitude(), toLat, toLon));
                    } catch (Exception e) {
                        reply("routed", "null");
                    }
                }
            }, "route").start();
        }

        @JavascriptInterface
        public String apps() {
            return appsJson;
        }

        @JavascriptInterface
        public String obdDevices() {
            JSONArray out = new JSONArray();
            try {
                android.bluetooth.BluetoothAdapter a = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
                if (a != null) for (android.bluetooth.BluetoothDevice d : a.getBondedDevices()) {
                    out.put(new JSONObject().put("name", String.valueOf(d.getName())).put("addr", d.getAddress()));
                }
            } catch (Exception ignored) {
            }
            return out.toString();
        }

        @JavascriptInterface
        public void obdConnect(String mode, String addr) {
            prefs().edit().putString("obd_mode", mode).putString("obd_addr", addr).apply();
            startObd(mode, addr);
        }

        @JavascriptInterface
        public String obdChoice() {
            return prefs().getString("obd_mode", "auto") + "|" + prefs().getString("obd_addr", "");
        }

        @JavascriptInterface
        public int sound(int volume, String which) {
            return playWelcome(Math.max(0, Math.min(100, volume)) / 100f, which);
        }

        @JavascriptInterface
        public boolean hasSound(String which) {
            return soundFile(which).exists();
        }

        /** Abre a rota para um endereço no app de navegação escolhido. */
        @JavascriptInterface
        public void navigate(String pkg, String where) {
            String q = Uri.encode(where);
            String url = "com.waze".equals(pkg) ? "waze://?q=" + q + "&navigate=yes" : "google.navigation:q=" + q;
            open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg));
        }

        @JavascriptInterface
        public void window(final boolean full, final boolean keep) {
            runOnUiThread(new Runnable() {
                public void run() {
                    immersive = full;
                    applyImmersive();
                    if (keep) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }

        @JavascriptInterface
        public void launch(String pkg) {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            open(i != null ? i : new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)));
        }

        /** Teste de janela: tenta abrir o Maps ocupando só a área do mapa (frações da tela). */
        @JavascriptInterface
        public void mapsWindow(final float left, final float top, final float right, final float bottom) {
            runOnUiThread(new Runnable() {
                public void run() {
                    Intent i = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.maps");
                    if (i == null || Build.VERSION.SDK_INT < 24) {
                        launch("com.google.android.apps.maps");
                        return;
                    }
                    int w = web.getWidth(), h = web.getHeight();
                    ActivityOptions o = ActivityOptions.makeBasic();
                    o.setLaunchBounds(new Rect((int) (w * left), (int) (h * top), (int) (w * right), (int) (h * bottom)));
                    try {
                        ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class).invoke(o, 5);
                    } catch (Throwable ignored) {
                    }
                    try {
                        startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), o.toBundle());
                    } catch (Exception e) {
                        launch("com.google.android.apps.maps");
                    }
                }
            });
        }

        @JavascriptInterface
        public void action(String what) {
            if ("phone".equals(what)) open(new Intent(Intent.ACTION_DIAL));
            else if ("sms".equals(what)) open(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MESSAGING));
            else if ("assistant".equals(what)) open(new Intent(Intent.ACTION_VOICE_COMMAND));
            else if ("notifications".equals(what)) open(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
            else if ("settings".equals(what)) open(new Intent(android.provider.Settings.ACTION_SETTINGS));
            else if ("home".equals(what)) open(new Intent(android.provider.Settings.ACTION_HOME_SETTINGS));
            else if ("bluetooth".equals(what)) open(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
            else if ("wifi".equals(what)) open(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
            else if ("logo".equals(what)) pick(PICK_LOGO, "image/*");
            else if ("sound".equals(what)) pick(PICK_SOUND, "audio/*");
        }
    }
}
