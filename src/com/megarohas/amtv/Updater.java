package com.megarohas.amtv;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates from this fork's GitHub pre-release, like SmartTube: a check at start (at most every
 * 6 hours) and from Settings; when a newer build is out, one OK downloads it and Android's own
 * installer asks to confirm. Only in builds made by the fork's CI, which put assets/update.json
 * ({"repo","tag","apk"}) in the APK and "versionCode: N" in the release notes.
 */
final class Updater {
    private static final String TAG = MainActivity.TAG;
    private static final long EVERY = 6 * 3600_000L;
    private static final Pattern VERSION = Pattern.compile("versionCode:\\s*(\\d+)");

    interface Strings {
        String get(String name, Object... args);
    }

    private Updater() {}

    /** The fork's release this build follows, or null (an official build: no updates from here). */
    static JSONObject source(Context c) {
        try (InputStream in = c.getAssets().open("update.json")) {
            JSONObject o = new JSONObject(new String(readAll(in, 4096), "UTF-8"));
            String repo = o.optString("repo"), tag = o.optString("tag"), apk = o.optString("apk");
            boolean ok = repo.matches("[\\w.-]+/[\\w.-]+") && tag.matches("[\\w.-]+") && apk.matches("[\\w.-]+\\.apk");
            return ok ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** manual: from Settings (always checks, and says when there is nothing new). */
    static void check(Activity a, boolean manual, Strings s) {
        JSONObject src = source(a);
        if (src == null) {
            if (manual) toast(a, s.get("update_not_this_build"));
            return;
        }
        android.content.SharedPreferences sp = a.getSharedPreferences("amtv", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!manual && now - sp.getLong("updateChecked", 0) < EVERY) return;
        sp.edit().putLong("updateChecked", now).apply();
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(new String(get("https://api.github.com/repos/" + src.getString("repo")
                        + "/releases/tags/" + src.getString("tag"), 1 << 20), "UTF-8"));
                Matcher m = VERSION.matcher(rel.optString("body"));
                long remote = m.find() ? Long.parseLong(m.group(1)) : -1, local = localVersion(a);
                String url = null;
                JSONArray assets = rel.optJSONArray("assets");
                for (int i = 0; assets != null && i < assets.length(); i++) {
                    JSONObject x = assets.getJSONObject(i);
                    if (src.getString("apk").equals(x.optString("name"))) url = x.optString("browser_download_url");
                }
                Log.i(TAG, "update check: local " + local + ", remote " + remote);
                String apk = url;
                a.runOnUiThread(() -> {
                    if (a.isFinishing()) return;
                    if (remote > local && apk != null && apk.startsWith("https://github.com/")) offer(a, apk, remote, s);
                    else if (manual) toast(a, s.get("update_none"));
                });
            } catch (Exception e) {
                Log.w(TAG, "update check: " + e);
                if (manual) a.runOnUiThread(() -> toast(a, s.get("update_failed", e.getMessage())));
            }
        }, "amtv-update-check").start();
    }

    private static void offer(Activity a, String url, long version, Strings s) {
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(s.get("update_available"))
                .setMessage(s.get("update_message", String.valueOf(version)))
                .setPositiveButton(s.get("update_install"), (d, w) -> install(a, url, s))
                .setNegativeButton(s.get("update_later"), null)
                .show();
    }

    /** Download straight into an install session; Android then asks to confirm (PENDING_USER_ACTION). */
    private static void install(Activity a, String url, Strings s) {
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            toast(a, s.get("update_allow"));
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
            return;
        }
        toast(a, s.get("update_downloading"));
        Context app = a.getApplicationContext();
        new Thread(() -> {
            PackageInstaller pi = app.getPackageManager().getPackageInstaller();
            int id = -1;
            try {
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                p.setAppPackageName(app.getPackageName());
                id = pi.createSession(p);
                try (PackageInstaller.Session session = pi.openSession(id)) {
                    HttpURLConnection c = open(url);
                    try (InputStream in = c.getInputStream(); OutputStream out = session.openWrite("update.apk", 0, -1)) {
                        byte[] b = new byte[65536];
                        long total = 0;
                        for (int n; (n = in.read(b)) > 0; ) {
                            total += n;
                            if (total > 64L << 20) throw new IOException("APK too big");
                            out.write(b, 0, n);
                        }
                        session.fsync(out);
                    } finally {
                        c.disconnect();
                    }
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 /* FLAG_MUTABLE */ : 0);
                    PendingIntent done = PendingIntent.getBroadcast(app, id, new Intent(app, Result.class), flags);
                    session.commit(done.getIntentSender());
                }
                Log.i(TAG, "update downloaded, installing");
            } catch (Exception e) {
                Log.w(TAG, "update install: " + e);
                if (id >= 0) try { pi.abandonSession(id); } catch (Exception ignored) {}
                a.runOnUiThread(() -> toast(app, s.get("update_failed", e.getMessage())));
            }
        }, "amtv-update").start();
    }

    /** The installer's answer: show its confirmation, or say why it failed. */
    public static final class Result extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                Log.w(TAG, "update failed: " + status + " " + msg);
                toast(c, "AMTV: " + (msg != null ? msg : "update failed (" + status + ")"));
            }
        }
    }

    private static long localVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return Long.MAX_VALUE;                            // unknown: never offer
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "AMTV-updater");
        c.setInstanceFollowRedirects(true);
        int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            throw new IOException("HTTP " + code);
        }
        return c;
    }

    private static byte[] get(String url, int max) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            return readAll(in, max);
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        for (int n; (n = in.read(b)) > 0; ) {
            if (out.size() + n > max) throw new IOException("answer too big");
            out.write(b, 0, n);
        }
        return out.toByteArray();
    }

    private static void toast(Context c, String text) {
        Toast.makeText(c, text, Toast.LENGTH_LONG).show();
    }
}
