package io.github.alexgorbatchev.updater.probe;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;

import io.github.alexgorbatchev.updater.Updater;

/** Reports every state to logcat and takes its orders from intents. */
public final class Probe extends Activity {
    private static Updater updater;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        SharedPreferences saved = getSharedPreferences("saved", MODE_PRIVATE);
        int first = saved.getInt("first", 0);
        int version;
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
        if (first == 0) saved.edit().putInt("first", version).commit();
        Log.i("probe", "LIBRARY " + loaded());
        Log.i("probe", "RUNNING " + version + " since " + (first == 0 ? version : first));
        if (updater == null) {
            updater = new Updater(this, next -> Log.i("probe", next.kind + " " + next.reason));
            long every = getIntent().getLongExtra("every", 0);
            if (every > 0) updater.checkEvery(every);
        }
    }

    /** The version of the native library, or 0 in an app without one. */
    private static int loaded() {
        try {
            System.loadLibrary("probe");
        } catch (UnsatisfiedLinkError error) {
            Log.i("probe", "No library: " + error.getMessage());
            return 0;
        }
        return library(0);
    }

    private static native int library(int position);

    @Override
    protected void onNewIntent(Intent intent) {
        String order = intent.getStringExtra("do");
        if ("check".equals(order)) updater.check();
        if ("install".equals(order)) updater.install();
        if ("cancel".equals(order)) updater.cancel();
    }
}
