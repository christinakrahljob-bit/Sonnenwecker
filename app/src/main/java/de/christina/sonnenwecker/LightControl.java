package de.christina.sonnenwecker;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Schaltet das Licht der gewählten Räume an (mit Szene) und aus. Alle Netzaufrufe sind blockierend. */
final class LightControl {
    private LightControl() { }

    static final class Room {
        String id = "", name = "", group = "", scene = "", sceneName = "";
    }

    /** Fehler, dessen Text direkt angezeigt werden kann. */
    static final class UserException extends Exception {
        UserException(String s) { super(s); }
    }

    // ---------- Gespeicherte Auswahl ----------

    static List<Room> load(Prefs p) { return parse(p.lightRooms()); }

    static void save(Prefs p, List<Room> rooms) { p.setString("lightRooms", toJson(rooms)); }

    static List<Room> parse(String json) {
        List<Room> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Room r = new Room();
                r.id = o.getString("id");
                r.name = o.getString("name");
                r.group = o.getString("group");
                r.scene = o.optString("scene", "");
                r.sceneName = o.optString("sceneName", "");
                out.add(r);
            }
        } catch (Exception e) {
            out.clear();
        }
        return out;
    }

    static String toJson(List<Room> rooms) {
        JSONArray a = new JSONArray();
        try {
            for (Room r : rooms) {
                a.put(new JSONObject().put("id", r.id).put("name", r.name).put("group", r.group)
                        .put("scene", r.scene).put("sceneName", r.sceneName));
            }
        } catch (Exception ignored) {
        }
        return a.toString();
    }

    // ---------- Von der Bridge lesen ----------

    static List<Room> fetchRooms(String ip, String user) throws Exception {
        JSONArray a = HueClient.list(ip, user, "room");
        List<Room> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            Room r = new Room();
            r.id = o.getString("id");
            r.name = name(o);
            JSONArray services = o.optJSONArray("services");
            for (int k = 0; services != null && k < services.length(); k++) {
                JSONObject s = services.getJSONObject(k);
                if ("grouped_light".equals(s.optString("rtype"))) r.group = s.getString("rid");
            }
            if (!r.group.isEmpty()) out.add(r); // Räume ohne Lampen auslassen
        }
        return out;
    }

    /** Szenen eines Raums als {id, Name}. */
    static List<String[]> fetchScenes(String ip, String user, String roomId) throws Exception {
        JSONArray a = HueClient.list(ip, user, "scene");
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            JSONObject g = o.optJSONObject("group");
            if (g != null && roomId.equals(g.optString("rid"))) out.add(new String[]{o.getString("id"), name(o)});
        }
        out.sort((x, y) -> x[1].compareToIgnoreCase(y[1]));
        return out;
    }

    private static String name(JSONObject o) {
        JSONObject md = o.optJSONObject("metadata");
        return md != null ? md.optString("name", "") : "";
    }

    /** Vorauswahl: alle Räume, wenn es höchstens zwei gibt, sonst Wohnzimmer und Schlafzimmer. */
    static List<Room> pickDefault(List<Room> all) {
        if (all.size() <= 2) return all;
        List<Room> out = new ArrayList<>();
        for (Room r : all) {
            String n = r.name.toLowerCase(Locale.GERMANY);
            if (n.contains("wohnzimmer") || n.contains("schlafzimmer")) out.add(r);
        }
        return out;
    }

    /** Gespeicherte Räume; beim ersten Mal werden sie von der Bridge geholt und gespeichert. */
    static List<Room> ensureRooms(Prefs p) throws Exception {
        List<Room> rooms = load(p);
        if (!rooms.isEmpty()) return rooms;
        rooms = pickDefault(fetchRooms(p.hueIp(), p.hueUser()));
        if (rooms.isEmpty()) throw new UserException("Räume in der App wählen");
        save(p, rooms);
        return rooms;
    }

    /** Brennt in mindestens einem der Räume Licht? */
    static boolean anyOn(String ip, String user, List<Room> rooms) throws Exception {
        JSONArray a = HueClient.list(ip, user, "grouped_light");
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            JSONObject on = o.optJSONObject("on");
            for (Room r : rooms) {
                if (r.group.equals(o.optString("id")) && on != null && on.optBoolean("on", false)) return true;
            }
        }
        return false;
    }

    // ---------- Schalten ----------

    /**
     * Schaltet alle Räume gleichzeitig. Ein Raum, der nicht reagiert, hält die anderen nicht auf.
     * @return Hinweis (z. B. gelöschte Szene) oder null
     */
    static String switchAll(String ip, String user, List<Room> rooms, boolean on) throws Exception {
        Exception[] errors = new Exception[rooms.size()];
        String[] notes = new String[rooms.size()];
        Thread[] threads = new Thread[rooms.size()];
        for (int i = 0; i < threads.length; i++) {
            int n = i;
            threads[i] = new Thread(() -> {
                try {
                    notes[n] = switchRoom(ip, user, rooms.get(n), on);
                } catch (Exception e) {
                    errors[n] = e;
                }
            });
            threads[i].start();
        }
        for (Thread t : threads) t.join();

        int failed = 0;
        Exception first = null;
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < errors.length; i++) {
            if (errors[i] == null) continue;
            failed++;
            if (first == null) first = errors[i];
            names.append(names.length() > 0 ? ", " : "").append(rooms.get(i).name);
        }
        if (failed == rooms.size() && first != null) throw first;
        if (failed > 0) throw new UserException(names + " reagiert nicht");
        for (String s : notes) if (s != null) return s;
        return null;
    }

    private static String switchRoom(String ip, String user, Room r, boolean on) throws Exception {
        if (on && !r.scene.isEmpty()) {
            try {
                HueClient.recallScene(ip, user, r.scene);
                return null;
            } catch (HueClient.BridgeException e) {
                if (e.code == 401 || e.code == 403) throw e;
                // Szene wurde z. B. in der Hue-App gelöscht: Licht trotzdem einschalten.
                HueClient.setGroup(ip, user, r.group, true);
                return "Szene „" + r.sceneName + "“ fehlt";
            }
        }
        HueClient.setGroup(ip, user, r.group, on);
        return null;
    }

    /** Kurzer, verständlicher Text für Widget und Einstellungen. */
    static String explain(Exception e) {
        if (e instanceof UserException) return e.getMessage();
        if (e instanceof HueClient.BridgeException) {
            int c = ((HueClient.BridgeException) e).code;
            if (c == 401 || c == 403) return "Bridge neu koppeln";
            if (c == 429 || c == 503) return "Bridge ist überlastet";
            return "Bridge meldet Fehler " + c;
        }
        if (e instanceof IOException) return "Bridge nicht erreichbar";
        return "Unerwartete Antwort der Bridge";
    }
}
