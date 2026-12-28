package com.modu.wereadlite;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.File;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.HttpsURLConnection;

/**
 * 正文插图加载：内存 LRU(12) + 磁盘原始字节缓存(cache/illust)。
 * 解码按目标宽高做采样，避免高分辨率插图在低内存墨水屏上 OOM。
 */
final class Illustrations {

    interface Callback {
        /** 主线程回调；失败时 bmp 为 null。 */
        void onImage(String key, Bitmap bmp);
    }

    private static final int MEM_MAX = 12;
    private static final Map<String, Bitmap> MEM = new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
            return size() > MEM_MAX;
        }
    };
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private static File dir;
    private static volatile boolean compat;

    private Illustrations() {
    }

    static void init(Context ctx, boolean compatMode) {
        compat = compatMode;
        if (dir == null && ctx != null) {
            dir = new File(ctx.getCacheDir(), "illust");
            if (!dir.exists()) dir.mkdirs();
        }
    }

    static void clearMemory() {
        synchronized (MEM) {
            MEM.clear();
        }
    }

    /** key 用图片 URL 本身，方便回调直接定位到对应插图。 */
    static void load(final String key, final int maxW, final int maxH, final Callback cb) {
        Bitmap hit;
        synchronized (MEM) {
            hit = MEM.get(key);
        }
        if (hit != null && !hit.isRecycled()) {
            cb.onImage(key, hit);
            return;
        }
        final String norm = normalize(key);
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = decodeFor(norm, maxW, maxH);
                if (bmp != null) {
                    synchronized (MEM) {
                        MEM.put(key, bmp);
                    }
                }
                UI.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onImage(key, bmp);
                    }
                });
            }
        });
    }

    private static String normalize(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.startsWith("file:")) return u;
        return Protocol.normalizeImageUrl(u);
    }

    private static Bitmap decodeFor(String url, int maxW, int maxH) {
        try {
            if (url.startsWith("file:")) {
                File f = new File(url.substring(5));
                if (f.exists()) return decodeFile(f, maxW, maxH);
                return null;
            }
            File cached = diskFile(url);
            if (cached.exists() && cached.length() > 128) {
                Bitmap b = decodeFile(cached, maxW, maxH);
                if (b != null) return b;
                cached.delete();
            }
            byte[] data = fetch(url);
            if (data == null || data.length < 128) return null;
            writeBytes(data, cached);
            return decodeBytes(data, maxW, maxH);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] fetch(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            if (conn instanceof HttpsURLConnection) {
                ((HttpsURLConnection) conn).setSSLSocketFactory(Tls.get(compat));
            }
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(25000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", Protocol.UA);
            conn.setRequestProperty("Accept", "image/*,*/*;q=0.8");
            conn.setRequestProperty("Referer", Protocol.BASE + "/");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                // 单张插图超过 24MB 直接放弃，防坏图拖垮内存
                if (total > 24 * 1024 * 1024) {
                    in.close();
                    return null;
                }
                out.write(buf, 0, n);
            }
            in.close();
            return out.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    private static Bitmap decodeFile(File f, int maxW, int maxH) {
        String p = f.getAbsolutePath();
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(p, probe);
        int sw = probe.outWidth;
        int sh = probe.outHeight;
        if (sw <= 0 || sh <= 0) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = sample(sw, sh, maxW, maxH);
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeFile(p, o);
        return shrink(bmp, maxW, maxH);
    }

    private static Bitmap decodeBytes(byte[] data, int maxW, int maxH) {
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, probe);
        probe.inSampleSize = sample(probe.outWidth, probe.outHeight, maxW, maxH);
        probe.inJustDecodeBounds = false;
        probe.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, probe);
        return shrink(bmp, maxW, maxH);
    }


    private static int sample(int sw, int sh, int maxW, int maxH) {
        if (sw <= 0 || sh <= 0 || maxW <= 0 || maxH <= 0) return 1;
        int ratio = Math.min(sw / maxW, sh / maxH);
        int s = 1;
        while (s * 2 <= ratio && s < 16) s *= 2;
        return s;
    }

    private static Bitmap shrink(Bitmap bmp, int maxW, int maxH) {
        if (bmp == null || maxW <= 0 || maxH <= 0) return bmp;
        float w = bmp.getWidth();
        float h = bmp.getHeight();
        float scale = Math.min(maxW / w, maxH / h);
        if (scale >= 1f) return bmp;
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        Bitmap out = Bitmap.createScaledBitmap(bmp, nw, nh, true);
        if (out != bmp) bmp.recycle();
        return out;
    }

    private static File diskFile(String url) {
        try {
            byte[] md = java.security.MessageDigest.getInstance("MD5").digest(
                    url.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : md) {
                String h = Integer.toHexString(b & 0xFF);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            sb.append(".bin");
            return new File(dir, sb.toString());
        } catch (Exception e) {
            return new File(dir, Integer.toHexString(url.hashCode()) + ".bin");
        }
    }

    private static void writeBytes(byte[] data, File file) {
        FileOutputStream os = null;
        try {
            os = new FileOutputStream(file);
            os.write(data);
            os.close();
        } catch (Throwable ignore) {
            try {
                if (os != null) os.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
