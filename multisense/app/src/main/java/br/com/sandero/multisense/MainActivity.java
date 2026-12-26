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

    /** Quando a tela volta depois de um tempo apagada (carro ligado de novo), dá as boas-vindas. */
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) offAt = SystemClock.elapsedRealtime();
            else if (offAt > 0 && SystemClock.elapsedRealtime() - offAt > 20000) web.evaluateJavascript("welcome()", null);
        }
    };

    private final LocationListener gps = new LocationListener() {
        public void onLocationChanged(Location l) {
            last = l;
            lastAt = SystemClock.elapsedRealtime();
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
        web.loadUrl("file:///android_asset/index.html");
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 1);
        } else {
            startGps();
        }
        SharedPreferences p = prefs();
        keepSounds();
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
            try (InputStream in = getAssets().open(n); FileOutputStream o = new FileOutputStream(new File(getFilesDir(), n))) {
                byte[] buf = new byte[8192];
                for (int r; (r = in.read(buf)) > 0; ) o.write(buf, 0, r);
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
                int speed = ob == null ? -1 : ob.speed;
                if (speed < 0 && l != null && l.hasSpeed() && SystemClock.elapsedRealtime() - lastAt < 4000) {
                    speed = Math.round(l.getSpeed() * 3.6f);
                }
                o.put("speed", speed);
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
                        o.put("artKey", title + "|" + artist);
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
            Bitmap b = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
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
            else if ("logo".equals(what)) pick(PICK_LOGO, "image/*");
            else if ("sound".equals(what)) pick(PICK_SOUND, "audio/*");
        }
    }
}
