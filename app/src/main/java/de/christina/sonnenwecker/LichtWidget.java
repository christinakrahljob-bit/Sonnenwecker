package de.christina.sonnenwecker;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.RemoteViews;
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Widget für den Startbildschirm: Licht in den gewählten Räumen an und aus. */
public class LichtWidget extends AppWidgetProvider {
    static final String ACTION_ON = "de.christina.sonnenwecker.LICHT_AN";
    static final String ACTION_OFF = "de.christina.sonnenwecker.LICHT_AUS";
    /** Android erlaubt einem Tipp auf das Widget rund 10 Sekunden Arbeit. */
    private static final long LIMIT_MS = 9000;
    /** Ab dieser Höhe ist Platz für die Titelzeile. */
    private static final int TITLE_FROM_DP = 100;

    private static final Object LOCK = new Object();
    /** Bei schnellem Hin und Her zählt nur der letzte Tipp. */
    private static final AtomicInteger LATEST = new AtomicInteger();

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent.getAction();
        if (ACTION_ON.equals(action) || ACTION_OFF.equals(action)) {
            boolean on = ACTION_ON.equals(action);
            int mine = LATEST.incrementAndGet();
            showAll(ctx, on ? "on" : "off", on ? "Schalte ein …" : "Schalte aus …");
            background(() -> tap(ctx.getApplicationContext(), on, mine));
        } else {
            super.onReceive(ctx, intent);
        }
    }

    @Override
    public void onUpdate(Context ctx, AppWidgetManager m, int[] ids) {
        showAll(ctx, new Prefs(ctx).lightState(), null);
        int seen = LATEST.get();
        background(() -> refresh(ctx.getApplicationContext(), seen));
    }

    @Override
    public void onAppWidgetOptionsChanged(Context ctx, AppWidgetManager m, int id, Bundle options) {
        m.updateAppWidget(id, views(ctx, options, new Prefs(ctx).lightState(), null));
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

    private static void tap(Context ctx, boolean on, int mine) {
        synchronized (LOCK) {
            if (mine != LATEST.get()) return;
            Prefs p = new Prefs(ctx);
            String word = on ? "an" : "aus";
            String problem = null;
            boolean switched = false;
            try {
                problem = run(ctx, p, on);
                switched = true;
                p.setString("lightState", on ? "on" : "off");
            } catch (Exception e) {
                problem = LightControl.explain(e);
                p.log("⚠ Licht-Widget (" + word + "): " + problem + " – " + e.getMessage());
            }
            if (switched) p.log("Licht-Widget: " + word + " ✓" + (problem != null ? " – " + problem : ""));
            if (mine != LATEST.get()) return;
            showAll(ctx, p.lightState(), problem);
            if (problem != null) toast(ctx, "Licht: " + problem);
        }
    }

    private static String run(Context ctx, Prefs p, boolean on) throws Exception {
        if (p.hueUser().isEmpty() || p.hueIp().isEmpty()) throw new LightControl.UserException("Bridge nicht gekoppelt");
        if (!onWifi(ctx)) throw new LightControl.UserException("Handy ist nicht im WLAN");
        try {
            return LightControl.switchAll(p.hueIp(), p.hueUser(), LightControl.ensureRooms(p), on);
        } catch (IOException e) {
            // Vielleicht hat der Router der Bridge eine neue Adresse gegeben.
            String ip = null;
            try {
                ip = HueClient.discover();
            } catch (Exception ignored) {
            }
            if (ip == null || ip.isEmpty() || ip.equals(p.hueIp())) throw e;
            List<LightControl.Room> rooms = LightControl.load(p);
            if (rooms.isEmpty()) rooms = LightControl.pickDefault(LightControl.fetchRooms(ip, p.hueUser()));
            if (rooms.isEmpty()) throw new LightControl.UserException("Räume in der App wählen");
            String note = LightControl.switchAll(ip, p.hueUser(), rooms, on);
            p.setString("hueIp", ip); // erst speichern, wenn unsere Bridge dort wirklich geantwortet hat
            LightControl.save(p, rooms);
            p.log("Hue Bridge hat eine neue Adresse: " + ip + " ✓");
            return note;
        }
    }

    /** Fragt still nach, ob gerade Licht brennt (z. B. weil woanders geschaltet wurde). */
    private static void refresh(Context ctx, int seen) {
        synchronized (LOCK) {
            Prefs p = new Prefs(ctx);
            String state = "";
            if (!p.hueUser().isEmpty() && onWifi(ctx)) {
                try {
                    state = LightControl.anyOn(p.hueIp(), p.hueUser(), LightControl.ensureRooms(p)) ? "on" : "off";
                } catch (Exception ignored) {
                }
            }
            if (seen != LATEST.get()) return;
            p.setString("lightState", state);
            showAll(ctx, state, null);
        }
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

    private static void showAll(Context ctx, String state, String message) {
        AppWidgetManager m = AppWidgetManager.getInstance(ctx);
        for (int id : m.getAppWidgetIds(new ComponentName(ctx, LichtWidget.class))) {
            m.updateAppWidget(id, views(ctx, m.getAppWidgetOptions(id), state, message));
        }
    }

    private static RemoteViews views(Context ctx, Bundle options, String state, String message) {
        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.licht_widget);
        int height = options != null ? options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) : 0;
        v.setViewVisibility(R.id.w_head, height >= TITLE_FROM_DP ? View.VISIBLE : View.GONE);
        v.setTextViewText(R.id.w_title, message != null ? message : "Licht");
        half(v, R.id.w_btn_on, R.id.w_btn_on_plain, R.id.w_btn_on_active, "Licht an", "on".equals(state));
        half(v, R.id.w_btn_off, R.id.w_btn_off_plain, R.id.w_btn_off_active, "Licht aus", "off".equals(state));
        v.setOnClickPendingIntent(R.id.w_btn_on, send(ctx, ACTION_ON));
        v.setOnClickPendingIntent(R.id.w_btn_off, send(ctx, ACTION_OFF));
        v.setOnClickPendingIntent(R.id.w_head, PendingIntent.getActivity(ctx, 0,
                new Intent(ctx, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        return v;
    }

    private static void half(RemoteViews v, int box, int plain, int active, String label, boolean selected) {
        v.setViewVisibility(plain, selected ? View.GONE : View.VISIBLE);
        v.setViewVisibility(active, selected ? View.VISIBLE : View.GONE);
        v.setContentDescription(box, selected ? label + ", aktiv" : label);
    }

    private static PendingIntent send(Context ctx, String action) {
        Intent i = new Intent(ctx, LichtWidget.class).setAction(action).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        return PendingIntent.getBroadcast(ctx, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
