package de.christina.sonnenwecker;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.RemoteViews;
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Widget für den Startbildschirm: ein Lichtschalter pro Raum. Ein Tipp schaltet den Raum um. */
public class LichtWidget extends AppWidgetProvider {
    static final String ACTION_TOGGLE = "de.christina.sonnenwecker.LICHT_UMSCHALTEN";
    static final String EXTRA_ROOM = "room";
    /** Android erlaubt einem Tipp auf das Widget rund 10 Sekunden Arbeit. */
    private static final long LIMIT_MS = 9000;
    /** So lange gilt nach dem Schalten der eigene Stand, weil die Bridge ihn verzögert meldet. */
    private static final long FRESH_MS = 4000;

    /** Pro Raum eine Sperre, damit sich zwei Räume nicht gegenseitig aufhalten. */
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();
    private static final Map<String, Long> SWITCHED_AT = new ConcurrentHashMap<>();
    private static final Map<String, Integer> BUSY = new ConcurrentHashMap<>();
    private static final Map<String, String> ERRORS = new ConcurrentHashMap<>();

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String room = intent.getStringExtra(EXTRA_ROOM);
        if (ACTION_TOGGLE.equals(intent.getAction()) && room != null) {
            ERRORS.remove(room);
            BUSY.merge(room, 1, Integer::sum);
            showAll(ctx);
            Context app = ctx.getApplicationContext();
            background(() -> toggle(app, room));
        } else {
            super.onReceive(ctx, intent);
        }
    }

    @Override
    public void onUpdate(Context ctx, AppWidgetManager m, int[] ids) {
        showAll(ctx);
        Context app = ctx.getApplicationContext();
        background(() -> refresh(app));
    }

    @Override
    public void onAppWidgetOptionsChanged(Context ctx, AppWidgetManager m, int id, Bundle options) {
        m.updateAppWidget(id, views(ctx, options));
    }

    /** Nach einer Änderung in den Einstellungen: neu zeichnen und den Zustand der Räume nachfragen. */
    static void updateNow(Context ctx) {
        Context app = ctx.getApplicationContext();
        showAll(app);
        new Thread(() -> refresh(app), "licht-widget").start();
    }

    private void background(Runnable work) {
        PendingResult pr = goAsync();
        Thread t = new Thread(work, "licht-widget");
        t.start();
        new Thread(() -> {
            try {
                t.join(LIMIT_MS);
            } catch (InterruptedException ignored) {
            } finally {
                pr.finish();
            }
        }).start();
    }

    // ---------- Schalten ----------

    private static void toggle(Context ctx, String roomId) {
        String problem = null;
        synchronized (LOCKS.computeIfAbsent(roomId, k -> new Object())) {
            Prefs p = new Prefs(ctx);
            LightControl.Room room = null;
            for (LightControl.Room r : LightControl.load(p)) if (r.id.equals(roomId)) room = r;
            String label = room != null ? room.name : "Licht";
            try {
                if (room == null) throw new LightControl.UserException("Räume in der App wählen");
                if (p.hueUser().isEmpty() || p.hueIp().isEmpty()) throw new LightControl.UserException("Bridge nicht gekoppelt");
                if (!onWifi(ctx)) throw new LightControl.UserException("Handy ist nicht im WLAN");
                try {
                    problem = toggleAt(p, p.hueIp(), room);
                } catch (IOException e) {
                    // Vielleicht hat der Router der Bridge eine neue Adresse gegeben.
                    String ip = null;
                    try {
                        ip = HueClient.discover();
                    } catch (Exception ignored) {
                    }
                    if (ip == null || ip.isEmpty() || ip.equals(p.hueIp())) throw e;
                    problem = toggleAt(p, ip, room);
                    p.setString("hueIp", ip); // erst speichern, wenn unsere Bridge dort wirklich geantwortet hat
                    p.log("Hue Bridge hat eine neue Adresse: " + ip + " ✓");
                }
                p.log("Licht " + label + ": " + ("on".equals(p.lightState(roomId)) ? "an" : "aus") + " ✓"
                        + (problem != null ? " – " + problem : ""));
            } catch (Exception e) {
                problem = LightControl.explain(e);
                ERRORS.put(roomId, "Fehler");
                p.log("⚠ Licht " + label + ": " + problem + " – " + e.getMessage());
            } finally {
                BUSY.merge(roomId, -1, Integer::sum);
            }
            if (problem != null) toast(ctx, label + ": " + problem);
        }
        showAll(ctx);
    }

    private static String toggleAt(Prefs p, String ip, LightControl.Room r) throws Exception {
        Long at = SWITCHED_AT.get(r.id);
        boolean fresh = at != null && SystemClock.elapsedRealtime() - at < FRESH_MS;
        // Den echten Zustand umkehren, nicht den angezeigten: Das Licht kann auch woanders geschaltet worden sein.
        boolean on = fresh ? "on".equals(p.lightState(r.id)) : LightControl.isOn(ip, p.hueUser(), r);
        String note = LightControl.switchRoom(ip, p.hueUser(), r, !on);
        p.setLightState(r.id, on ? "off" : "on");
        SWITCHED_AT.put(r.id, SystemClock.elapsedRealtime());
        return note;
    }

    /** Fragt still nach, in welchen Räumen gerade Licht brennt. */
    private static void refresh(Context ctx) {
        Prefs p = new Prefs(ctx);
        long start = SystemClock.elapsedRealtime();
        Map<String, Boolean> states = null;
        if (!p.hueUser().isEmpty() && onWifi(ctx)) {
            try {
                states = LightControl.states(p.hueIp(), p.hueUser(), LightControl.ensureRooms(p));
            } catch (Exception ignored) {
            }
        }
        for (LightControl.Room r : LightControl.load(p)) {
            Long at = SWITCHED_AT.get(r.id);
            Integer busy = BUSY.get(r.id);
            // Wurde inzwischen geschaltet, ist die Antwort schon veraltet.
            if ((at != null && at > start - FRESH_MS) || (busy != null && busy > 0)) continue;
            Boolean on = states != null ? states.get(r.id) : null;
            p.setLightState(r.id, on == null ? "" : on ? "on" : "off");
            ERRORS.remove(r.id);
        }
        showAll(ctx);
    }

    private static boolean onWifi(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        NetworkCapabilities c = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
        return c != null && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
    }

    private static void toast(Context ctx, String s) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(ctx, s, Toast.LENGTH_LONG).show());
    }

    // ---------- Anzeige ----------

    private static synchronized void showAll(Context ctx) {
        AppWidgetManager m = AppWidgetManager.getInstance(ctx);
        for (int id : m.getAppWidgetIds(new ComponentName(ctx, LichtWidget.class))) {
            m.updateAppWidget(id, views(ctx, m.getAppWidgetOptions(id)));
        }
    }

    private static RemoteViews views(Context ctx, Bundle options) {
        Prefs p = new Prefs(ctx);
        List<LightControl.Room> rooms = LightControl.load(p);
        // Hochformat: Breite = MIN_WIDTH, Höhe = MAX_HEIGHT
        int width = options != null ? options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) : 0;
        int height = options != null ? options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) : 0;
        boolean stacked = height >= width; // Schalter so legen, dass die Tippflächen möglichst groß sind

        RemoteViews v = new RemoteViews(ctx.getPackageName(), stacked ? R.layout.licht_widget_v : R.layout.licht_widget);
        v.removeAllViews(android.R.id.background);
        int tile = stacked ? R.layout.licht_schalter_v : R.layout.licht_schalter_h;
        PendingIntent settings = PendingIntent.getActivity(ctx, 0,
                new Intent(ctx, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (rooms.isEmpty()) {
            v.addView(android.R.id.background, tile(ctx, tile, R.drawable.i_settings, "Licht-Widget einrichten", false, 255, false, settings));
            return v;
        }
        for (LightControl.Room r : rooms) {
            String state = p.lightState(r.id);
            Integer n = BUSY.get(r.id);
            boolean busy = n != null && n > 0;
            boolean error = ERRORS.containsKey(r.id);
            String text = busy ? "wird geschaltet" : error ? "Fehler beim Schalten"
                    : "on".equals(state) ? "an" : "off".equals(state) ? "aus" : "Zustand unbekannt";
            // Blasses Symbol: wird gerade geschaltet oder Zustand unbekannt
            int alpha = busy || state.isEmpty() ? 110 : 255;
            v.addView(android.R.id.background, tile(ctx, tile, icon(r.name), "Licht " + r.name + ", " + text,
                    "on".equals(state), alpha, error && !busy, send(ctx, r.id)));
        }
        return v;
    }

    private static int icon(String room) {
        String n = room.toLowerCase(Locale.GERMANY);
        if (n.contains("schlaf")) return R.drawable.i_bed;
        if (n.contains("wohn")) return R.drawable.i_couch;
        return R.drawable.i_sun;
    }

    private static RemoteViews tile(Context ctx, int layout, int icon, String description, boolean on, int alpha,
                                    boolean warn, PendingIntent tap) {
        RemoteViews t = new RemoteViews(ctx.getPackageName(), layout);
        int shown = on ? R.id.w_on : R.id.w_off;
        t.setViewVisibility(R.id.w_on, on ? View.VISIBLE : View.GONE);
        t.setViewVisibility(R.id.w_off, on ? View.GONE : View.VISIBLE);
        t.setImageViewResource(shown, icon);
        t.setInt(shown, "setImageAlpha", alpha);
        t.setViewVisibility(R.id.w_warn, warn ? View.VISIBLE : View.GONE);
        t.setContentDescription(R.id.w_tile, description);
        t.setOnClickPendingIntent(R.id.w_tile, tap);
        return t;
    }

    private static PendingIntent send(Context ctx, String roomId) {
        Intent i = new Intent(ctx, LichtWidget.class).setAction(ACTION_TOGGLE)
                .setData(Uri.parse("licht:" + roomId)) // unterscheidet die Schalter voneinander
                .putExtra(EXTRA_ROOM, roomId).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        return PendingIntent.getBroadcast(ctx, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
