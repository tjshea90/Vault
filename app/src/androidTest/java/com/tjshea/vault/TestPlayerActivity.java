package com.tjshea.vault;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.widget.TextView;

import java.io.FileInputStream;
import java.security.MessageDigest;

/**
 * Stands in for a video player: opens the address it is given and keeps reading it, slowly, the way a player does,
 * and says in the log what it saw (tag TestPlayer). Plain Java without libraries: it runs outside the tested app.
 */
public class TestPlayerActivity extends Activity {
    private static volatile int run = 0;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("Test player");
        setContentView(t);
        play(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); play(i); }

    private void play(Intent i) {
        final Uri u = i.getData();
        final int me = ++run;
        new Thread(() -> {
            try {
                String name = "?";
                try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
                    if (c != null && c.moveToFirst()) name = c.getString(c.getColumnIndex("_display_name"));
                }
                Log.i("TestPlayer", "open uri=" + u + " name=" + name + " type=" + i.getType() + " flags=" + Integer.toHexString(i.getFlags()));
                try (ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, "r"); FileInputStream in = new FileInputStream(p.getFileDescriptor())) {
                    long size = p.getStatSize();
                    byte[] b = new byte[64 * 1024];
                    if (size <= 32L << 20) {
                        MessageDigest d = MessageDigest.getInstance("SHA-256");
                        long total = 0;
                        for (int n; (n = in.read(b)) > 0; ) { d.update(b, 0, n); total += n; }
                        StringBuilder s = new StringBuilder();
                        for (byte x : d.digest()) s.append(String.format("%02x", x));
                        Log.i("TestPlayer", "read bytes=" + total + " sha256=" + s);
                    }
                    // Playing: the next piece every quarter second, a megabyte further on each time, so that every
                    // read really asks Vault (nothing of it was read ahead), until the file ends or another one comes.
                    for (long at = 0; me == run && at < size; at += 1 << 20) {
                        in.getChannel().position(at);
                        if (in.read(b) < 0) throw new java.io.IOException("end");
                        if (at % (4 << 20) == 0) Log.i("TestPlayer", "playing at " + (at >> 20) + " MB");
                        Thread.sleep(250);
                    }
                    Log.i("TestPlayer", "finished");
                }
            } catch (Throwable x) {
                Log.i("TestPlayer", "stopped: " + x);
            }
        }).start();
    }
}
