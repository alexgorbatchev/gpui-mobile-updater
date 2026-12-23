package io.github.alexgorbatchev.updater;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.MalformedURLException;
import java.net.URL;

/** One published version, reduced to the package this device can run. */
public final class Release {
    static final int SCHEMA = 1;
    static final long MAX_BYTES = 512L << 20;

    public final long versionCode;
    public final String versionName;
    public final String notes;
    public final long size;
    final String sha256;
    final URL url;

    private Release(JSONObject release, JSONObject apk)
            throws JSONException, MalformedURLException {
        versionCode = release.getLong("versionCode");
        versionName = release.getString("versionName");
        notes = release.optString("notes");
        size = apk.getLong("size");
        sha256 = apk.getString("sha256");
        url = new URL(apk.getString("url"));
        if (size <= 0 || size > MAX_BYTES) throw new JSONException("Unusable size " + size);
        if (!sha256.matches("[0-9a-f]{64}")) throw new JSONException("Unusable SHA-256");
        if (!Http.allowed(url)) throw new JSONException("Downloads must use HTTPS");
    }

    /**
     * Returns null when the manifest offers this device nothing newer. A manifest from a later
     * schema, or a package in a form this version cannot open, also counts as nothing to offer.
     */
    static Release parse(String manifest, long installed, int sdk, String[] abis)
            throws JSONException, MalformedURLException {
        JSONObject release = new JSONObject(manifest);
        if (release.getInt("schema") != SCHEMA) return null;
        if (release.getLong("versionCode") <= installed) return null;
        if (release.optInt("minSdk") > sdk) return null;
        JSONObject apks = release.getJSONObject("apks");
        for (String abi : abis) {
            JSONObject apk = apks.optJSONObject(abi);
            if (apk != null) return apk.has("encryption") ? null : new Release(release, apk);
        }
        JSONObject universal = apks.optJSONObject("universal");
        return universal == null || universal.has("encryption")
                ? null
                : new Release(release, universal);
    }
}
