package br.com.sandero.multisense;

import android.app.Notification;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/**
 * "Acesso a notificações": exigido para ler a música que está tocando e usado também para
 * mostrar na tela inicial a próxima manobra da rota do Google Maps ou do Waze.
 */
public class MediaListener extends NotificationListenerService {
    /** Navegação em andamento, ou null. */
    static volatile JSONObject nav;
    private static volatile String navKey;

    @Override
    public void onListenerConnected() {
        try {
            for (StatusBarNotification n : getActiveNotifications()) onNotificationPosted(n);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification s) {
        try {
            String pkg = s.getPackageName();
            boolean maps = "com.google.android.apps.maps".equals(pkg);
            if (!maps && !"com.waze".equals(pkg)) return;
            Notification n = s.getNotification();
            if (!s.isOngoing() || (!maps && !"navigation".equals(n.category))) return;
            CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
            if (title == null) return;
            CharSequence text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
            CharSequence sub = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
            JSONObject o = new JSONObject().put("pkg", pkg).put("title", title.toString())
                    .put("text", text == null ? "" : text.toString()).put("sub", sub == null ? "" : sub.toString());
            String icon = icon(n);
            if (icon != null) o.put("icon", icon);
            navKey = s.getKey();
            nav = o;
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification s) {
        if (s.getKey().equals(navKey)) nav = null;
    }

    private String icon(Notification n) {
        if (Build.VERSION.SDK_INT < 23) return null;
        Icon i = n.getLargeIcon();
        if (i == null) return null;
        Drawable d = i.loadDrawable(this);
        if (d == null) return null;
        Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        d.setBounds(0, 0, 96, 96);
        d.draw(new Canvas(b));
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, o);
        return "data:image/png;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
    }
}
