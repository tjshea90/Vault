package com.tjshea.vault;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stands in for the editors there are: opens the address it is given and saves to it in the way it is told ("how"), as different apps
 * do it, and says in the log what it saw (tag TestEditor). Without "data" it goes on with the file it has open.
 * Plain Java without libraries: it runs outside the tested app, in its own process.
 */
public class TestEditorActivity extends Activity {
    private static final ExecutorService work = Executors.newSingleThreadExecutor();
    private static Uri file;
    /** Kept open between two orders, as PDF apps do. */
    private static ParcelFileDescriptor held;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("Test editor");
        setContentView(t);
        if (state == null) order(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); order(i); }

    private void order(final Intent i) {
        if (i.getData() != null) file = i.getData();
        final Uri u = file;
        final String how = i.getStringExtra("how") == null ? "read" : i.getStringExtra("how");
        final String text = i.getStringExtra("text") == null ? "" : i.getStringExtra("text");
        final int at = i.getIntExtra("at", 0);
        final int cut = i.getIntExtra("cut", -1);
        final int n = i.getIntExtra("n", 0);
        Log.i("TestEditor", "got " + n + " " + how + " action=" + i.getAction() + " type=" + i.getType() + " flags=" + Integer.toHexString(i.getFlags()) + " uri=" + u);
        work.execute(() -> {
            String said;
            try { said = "ok " + run(how, u, text.getBytes("UTF-8"), at, cut); } catch (Throwable x) { said = "failed " + x; }
            Log.i("TestEditor", "end " + n + " " + how + " " + said);
        });
    }

    private String run(String how, Uri u, byte[] b, int at, int cut) throws Exception {
        switch (how) {
            case "read": return read(u);
            case "ask": return ask(u);
            case "wt": case "w": case "rwt": case "wa":
                try (OutputStream o = getContentResolver().openOutputStream(u, how)) { o.write(b); }
                return read(u) + ask(u);
            case "slow": // the save takes a while, and there is time to lock Vault in the middle of it
                try (OutputStream o = getContentResolver().openOutputStream(u, "wt")) { o.write(b, 0, b.length / 2); o.flush(); Thread.sleep(3000); o.write(b, b.length / 2, b.length - b.length / 2); }
                return "";
            case "rw": // changes a part of it in place, and cuts or lengthens it
                try (ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, "rw"); FileOutputStream o = new FileOutputStream(p.getFileDescriptor())) { change(o, b, at, cut); }
                return read(u) + ask(u);
            case "hold":
                if (held == null) held = getContentResolver().openFileDescriptor(u, "rw");
                change(new FileOutputStream(held.getFileDescriptor()), b, at, cut);
                return read(u) + ask(u);
            case "again": // a second one while the first is still open
                try (ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, "rw"); FileOutputStream o = new FileOutputStream(p.getFileDescriptor())) { change(o, b, at, cut); }
                return "held=" + new String(all(new FileInputStream(held.getFileDescriptor()).getChannel()), "UTF-8");
            case "release":
                held.close(); held = null;
                return read(u) + ask(u);
            case "detach": case "detachrw": { // the bare file, as apps with their own C code take it
                int fd = getContentResolver().openFileDescriptor(u, how.equals("detach") ? "w" : "rw").detachFd();
                try (ParcelFileDescriptor p = ParcelFileDescriptor.adoptFd(fd); FileOutputStream o = new FileOutputStream(p.getFileDescriptor())) { change(o, b, at, cut); }
                return "";
            }
            case "nothing":
                getContentResolver().openOutputStream(u, "wt").close();
                return read(u);
            case "error": {
                ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, "wt");
                new FileOutputStream(p.getFileDescriptor()).write(b);
                p.closeWithError("no good");
                return read(u);
            }
            case "forget": { // never closed: Android does it when the memory is cleaned up
                forget(u, b);
                for (int k = 0; k < 20; k++) { System.gc(); System.runFinalization(); Thread.sleep(100); }
                return "";
            }
            case "crash": { // ends in the middle
                ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, at == 0 ? "wt" : "rw");
                change(new FileOutputStream(p.getFileDescriptor()), b, at, cut);
                Log.i("TestEditor", "crashing");
                Process.killProcess(Process.myPid());
                return "";
            }
            case "die":
                Process.killProcess(Process.myPid());
                return "";
            case "many":
                for (int k = 1; k <= 12; k++) try (OutputStream o = getContentResolver().openOutputStream(u, "wt")) { o.write((new String(b, "UTF-8") + " " + k).getBytes("UTF-8")); }
                return read(u) + ask(u);
            case "big": { // so many megabytes, in place or as a whole
                long t = System.nanoTime();
                byte[] m = new byte[1 << 20];
                java.util.Arrays.fill(m, b.length > 0 ? b[0] : 1);
                try (OutputStream o = getContentResolver().openOutputStream(u, "wt")) { for (int k = 0; k < at; k++) o.write(m); }
                long s = System.nanoTime();
                String after = ask(u);
                return "wrote in " + (s - t) / 1000000 + " ms, stored after " + (System.nanoTime() - s) / 1000000 + " ms " + after;
            }
            default: throw new IOException("no such way: " + how);
        }
    }

    private void forget(Uri u, byte[] b) throws IOException {
        ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, "w");
        new FileOutputStream(p.getFileDescriptor()).write(b);
    }

    private static void change(FileOutputStream o, byte[] b, int at, int cut) throws IOException {
        FileChannel c = o.getChannel();
        if (cut >= 0) c.truncate(cut);
        c.position(at);
        ByteBuffer x = ByteBuffer.wrap(b);
        while (x.hasRemaining()) c.write(x);
    }

    private static byte[] all(FileChannel c) throws IOException {
        ByteBuffer x = ByteBuffer.allocate((int) c.size());
        while (x.hasRemaining()) if (c.read(x, x.position()) < 0) break;
        return x.array();
    }

    private String read(Uri u) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[64 * 1024];
            for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            return "[" + o.toString("UTF-8") + "]";
        }
    }

    private String ask(Uri u) {
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            if (c == null || !c.moveToFirst()) return "no row";
            return "name=" + c.getString(c.getColumnIndex("_display_name")) + " size=" + c.getString(c.getColumnIndex("_size")) + " can=" + c.getString(c.getColumnIndex("flags"));
        }
    }
}
