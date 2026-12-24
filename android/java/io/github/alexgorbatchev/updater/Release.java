package io.github.alexgorbatchev.updater;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.List;

/** One published version, reduced to the package this device can run. */
public final class Release {
    static final int SCHEMA = 1;
    static final long MAX_BYTES = 512L << 20;

    public final long versionCode;
    public final String versionName;

    /**
     * What changed, in order. Show all of it with the offer. Never null, and empty only for a
     * release published before notes were required, which still has to be offered.
     */
    public final List<Note> notes;

    /**
     * Bytes to download. That is a patch if the release has one for the installed version, and
     * otherwise the APK. If a patch fails, the release is reported again with the size of the APK.
     */
    public final long size;

    final String sha256;
    final URL url;

    /** Whether the download has to be opened with {@link Encryption} first. */
    final boolean encrypted;

    /** The package to install. The same as the download unless that is a patch or encrypted. */
    final long apkSize;

    final String apkSha256;

    /** What the patch applies to, or null without one. */
    final Patch.Base base;

    /** This release without its patch, or null without one. */
    final Release whole;

    private Release(
            JSONObject release, JSONObject download, JSONObject apk, Patch.Base base, Release whole)
            throws JSONException, MalformedURLException {
        versionCode = release.getLong("versionCode");
        versionName = release.getString("versionName");
        notes = Note.parse(release.opt("notes"));
        size = size(download);
        sha256 = sha256(download);
        url = new URL(download.getString("url"));
        if (!Http.allowed(url)) throw new JSONException("Downloads must use HTTPS");
        encrypted = encrypted(download);
        apkSize = size(apk);
        apkSha256 = sha256(apk);
        this.base = base;
        this.whole = whole;
    }

    private static long size(JSONObject file) throws JSONException {
        long size = file.getLong("size");
        if (size <= 0 || size > MAX_BYTES) throw new JSONException("Unusable size " + size);
        return size;
    }

    private static boolean encrypted(JSONObject file) throws JSONException {
        if (!file.has("encryption")) return false;
        if (readable(file)) return true;
        throw new JSONException("Unknown encryption");
    }

    /** Returns false for an encryption that a later version introduced. */
    private static boolean readable(JSONObject file) {
        return !file.has("encryption") || Encryption.FORMAT.equals(file.opt("encryption"));
    }

    private static String sha256(JSONObject file) throws JSONException {
        String sha256 = file.getString("sha256");
        if (!sha256.matches("[0-9a-f]{64}")) throw new JSONException("Unusable SHA-256");
        return sha256;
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
            if (apk != null) return choose(release, apk, installed);
        }
        JSONObject universal = apks.optJSONObject("universal");
        return universal == null ? null : choose(release, universal, installed);
    }

    private static Release choose(JSONObject release, JSONObject apk, long installed)
            throws JSONException, MalformedURLException {
        if (!readable(apk)) return null;
        JSONObject content = apk.has("encryption") ? apk.getJSONObject("apk") : apk;
        Release whole = new Release(release, apk, content, null, null);
        try {
            JSONObject patches = apk.optJSONObject("patches");
            if (patches == null) return whole;
            JSONObject patch = patches.getJSONObject("from").optJSONObject("" + installed);
            Patch.Base base = base(patches.getString("base"));
            if (patch == null || base == null) return whole;
            Release patched = new Release(release, patch, patches, base, whole);
            return patched.size < whole.size ? patched : whole;
        } catch (JSONException | MalformedURLException error) {
            // The APK is described well enough to do without the patch.
            return whole;
        }
    }

    /** Returns null for a kind that a later version introduced. */
    private static Patch.Base base(String name) {
        switch (name) {
            case "contents":
                return Patch.Base.CONTENTS;
            case "apk":
                return Patch.Base.APK;
            default:
                return null;
        }
    }
}
