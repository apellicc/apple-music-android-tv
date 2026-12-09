package com.megarohas.amtv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Several Apple IDs on one TV: each profile has its own WebView data directory (cookies, local
 * storage, cache), so its own Apple Music sign-in, cached shelves and storefront.
 *
 * Profile 0 uses the WebView's default directory, so an install from before profiles keeps its
 * sign-in. Others use WebView.setDataDirectorySuffix("p" + id), which a process can set only once,
 * before any WebView: switching profiles restarts the app's process (see Restart).
 */
final class Profiles {
    static final class Profile {
        final int id;
        final String name;

        Profile(int id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private static final String KEY_LIST = "profiles", KEY_CURRENT = "profile";
    static final int MAX = 8, MAX_NAME = 30;

    private final SharedPreferences sp;
    private final String defaultName;                 // "Profile %1$d", in the interface's language

    Profiles(Context c, String defaultName) {
        sp = c.getSharedPreferences("amtv", Context.MODE_PRIVATE);
        this.defaultName = defaultName;
    }

    /** All profiles, in creation order; never empty (a fresh install has profile 0 only). */
    List<Profile> list() {
        ArrayList<Profile> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp.getString(KEY_LIST, "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                int id = o.getInt("id");
                if (id >= 0 && find(out, id) == null) out.add(new Profile(id, clean(o.optString("name"), id)));
            }
        } catch (JSONException e) { /* unreadable: start over with the default profile */ }
        if (out.isEmpty()) out.add(new Profile(0, String.format(defaultName, 1)));
        return out;
    }

    int current() {
        List<Profile> l = list();
        int id = sp.getInt(KEY_CURRENT, l.get(0).id);
        return find(l, id) != null ? id : l.get(0).id;
    }

    Profile get(int id) {
        return find(list(), id);
    }

    /** Written at once (commit): a profile switch kills the process right after. */
    void setCurrent(int id) {
        sp.edit().putInt(KEY_CURRENT, id).commit();
    }

    /** A new profile's id, or -1 when there are already MAX. */
    int add(String name) {
        List<Profile> l = list();
        if (l.size() >= MAX) return -1;
        int id = 0;
        for (Profile p : l) id = Math.max(id, p.id);
        id++;
        l.add(new Profile(id, clean(name, id)));
        save(l);
        return id;
    }

    void rename(int id, String name) {
        List<Profile> l = list();
        for (int i = 0; i < l.size(); i++) if (l.get(i).id == id) l.set(i, new Profile(id, clean(name, id)));
        save(l);
    }

    /** Forget a profile and delete its sign-in and data. Never the one this process is using. */
    boolean remove(Context c, int id, int inUse) {
        List<Profile> l = list();
        Profile p = find(l, id);
        if (p == null || id == inUse || l.size() < 2) return false;
        l.remove(p);
        save(l);
        sp.edit().remove(storefrontKey(id)).commit();
        String sfx = suffix(id);
        // WebView keeps its data in <data>/app_webview[_suffix] and its cache in <cache>/WebView[_suffix].
        deleteTree(new File(c.getDataDir(), sfx == null ? "app_webview" : "app_webview_" + sfx));
        deleteTree(new File(c.getCacheDir(), sfx == null ? "WebView" : "WebView_" + sfx));
        return true;
    }

    /** The WebView data directory suffix of a profile; null for profile 0 (the default directory). */
    static String suffix(int id) {
        return id == 0 ? null : "p" + id;
    }

    /** Where the account's storefront is remembered; profile 0 keeps the key from before profiles. */
    static String storefrontKey(int id) {
        return id == 0 ? "storefront" : "storefront.p" + id;
    }

    /** {"current":id,"list":[{"id":…,"name":…}]} for the interface's Settings. */
    String json(int inUse) {
        JSONObject o = new JSONObject();
        try {
            o.put("current", inUse);
            o.put("list", toJson(list()));
        } catch (JSONException e) { /* not with these values */ }
        return o.toString();
    }

    private void save(List<Profile> l) {
        sp.edit().putString(KEY_LIST, toJson(l).toString()).commit();
    }

    private static JSONArray toJson(List<Profile> l) {
        JSONArray a = new JSONArray();
        try {
            for (Profile p : l) a.put(new JSONObject().put("id", p.id).put("name", p.name));
        } catch (JSONException e) { /* not with these values */ }
        return a;
    }

    private String clean(String name, int id) {
        String n = name == null ? "" : name.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (n.length() > MAX_NAME) n = n.substring(0, MAX_NAME).trim();
        return n.isEmpty() ? String.format(defaultName, id + 1) : n;
    }

    private static Profile find(List<Profile> l, int id) {
        for (Profile p : l) if (p.id == id) return p;
        return null;
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}
