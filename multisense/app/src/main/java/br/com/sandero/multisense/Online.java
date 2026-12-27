package br.com.sandero.multisense;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/** Consultas pela internet: busca de endereço, cálculo de rota e capa da música. */
final class Online {
    private static final String AGENT = "SanderoMultiSense/0.4 (+https://github.com/erickhvianaa/sandero-launcher)";
    private static long lastSearch;

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestProperty("User-Agent", AGENT);
        c.setRequestProperty("Accept-Language", "pt-BR");
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            return o.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /** Endereços no OpenStreetMap (Nominatim), no máximo uma consulta por segundo. */
    static synchronized String search(String q, double lat, double lon) throws Exception {
        long wait = lastSearch + 1100 - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
        lastSearch = System.currentTimeMillis();
        String url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=5&countrycodes=br&q=" + URLEncoder.encode(q, "UTF-8");
        if (lat != 0 || lon != 0) url += "&viewbox=" + (lon - 0.4) + "," + (lat + 0.4) + "," + (lon + 0.4) + "," + (lat - 0.4);
        JSONArray in = new JSONArray(new String(get(url), "UTF-8")), out = new JSONArray();
        for (int i = 0; i < in.length(); i++) {
            JSONObject p = in.getJSONObject(i);
            out.put(new JSONObject().put("name", p.getString("display_name")).put("lat", p.getDouble("lat")).put("lon", p.getDouble("lon")));
        }
        return out.toString();
    }

    /** Rota de carro pelo servidor público do OSRM. */
    static String route(double lat, double lon, double toLat, double toLon) throws Exception {
        String url = "https://router.project-osrm.org/route/v1/driving/" + lon + "," + lat + ";" + toLon + "," + toLat + "?overview=full&geometries=geojson";
        JSONObject r = new JSONObject(new String(get(url), "UTF-8")).getJSONArray("routes").getJSONObject(0);
        return new JSONObject().put("dist", r.getDouble("distance")).put("time", r.getDouble("duration"))
                .put("points", r.getJSONObject("geometry").getJSONArray("coordinates")).toString();
    }

    /** Capa da música pelo catálogo do iTunes; usada quando o player não envia a imagem (Bluetooth). */
    static Bitmap cover(String title, String artist) throws Exception {
        String a = artist == null ? "" : artist;
        for (String term : new String[]{title + " " + a, title + " " + a.split("[,&;]")[0]}) {
            JSONArray r = new JSONObject(new String(get("https://itunes.apple.com/search?media=music&entity=song&limit=1&country=BR&term="
                    + URLEncoder.encode(term, "UTF-8")), "UTF-8")).getJSONArray("results");
            if (r.length() == 0) continue;
            byte[] img = get(r.getJSONObject(0).getString("artworkUrl100").replace("100x100", "600x600"));
            return BitmapFactory.decodeByteArray(img, 0, img.length);
        }
        return null;
    }
}
