package com.jeep.antigravity;

import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Files picked for a message: read here (a picture brought down to what the model takes, a file only checked), put in the box by Box. */
final class Attachments extends Part {
    Attachments(MainActivity app) { super(app); }

    void pickFiles() {
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            app.startActivityForResult(pick, MainActivity.PICK_FILES);
        } catch (android.content.ActivityNotFoundException e) {
            toast("没有可用的文件选择器");
        }
    }

    /** Files picked (the result of pickFiles): each is read off the main thread, then put in the box of the conversation open now. */
    void picked(Intent data) {
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        Chat chat = app.current;
        for (Uri uri : uris.subList(0, Math.min(8, uris.size()))) {
            work.execute(() -> {
                Chat.Attachment attached = readAttachment(uri);
                ui.post(() -> {
                    if (app.isFinishing() || app.isDestroyed() || attached == null) return;
                    chat.attachments.add(attached);
                    app.screen.updateChrome();
                });
            });
        }
    }

    private Chat.Attachment readAttachment(Uri uri) {
        String name = "file";
        long size = -1;
        try (Cursor c = app.getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), s = c.getColumnIndex(OpenableColumns.SIZE);
                if (n >= 0 && c.getString(n) != null) name = c.getString(n);
                if (s >= 0 && !c.isNull(s)) size = c.getLong(s);
            }
        } catch (RuntimeException ignored) {
            // name stays "file"
        }
        try {
            String type = app.getContentResolver().getType(uri);
            if (type != null && type.matches("image/(png|jpe?g|gif|webp|bmp|heic|heif|avif)")) {
                // agy scales a picture down to at most 2000 px / 4784 visual tokens anyway, so
                // keep animated GIFs and small already-compact images untouched, and re-encode
                // larger static images (and BMP/HEIC/HEIF/AVIF) as JPEG at model size to avoid
                // multi-MB IPC payloads, disk bloat, and slow uploads.
                boolean isGif = type.equals("image/gif");
                byte[] raw = type.matches("image/(bmp|heic|heif|avif)") ? null : readUpTo(uri, 10 << 20);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                if (raw != null) {
                    BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
                } else {
                    try (InputStream in = app.getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, o); }
                }
                int origW = o.outWidth, origH = o.outHeight;
                int longer = Math.max(origW, origH), sample = 1;
                boolean keepRaw = raw != null && (isGif || (raw.length <= 400 * 1024 && origW > 0 && origH > 0 && longer <= 2000));
                // Decoded only as large as needed (at least ~2000 px on the longer side for sharp JPEG output).
                while (longer / (sample * 2) >= 2000) sample *= 2;
                o.inJustDecodeBounds = false;
                o.inSampleSize = sample;
                Bitmap bmp;
                if (raw != null) {
                    bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
                } else {
                    try (InputStream in = app.getContentResolver().openInputStream(uri)) { bmp = BitmapFactory.decodeStream(in, null, o); }
                }
                if (bmp == null) {
                    ui.post(() -> { if (!app.isFinishing() && !app.isDestroyed()) toast("这张图片读不了"); });
                    return null;
                }
                int orientation = exifOrientation(raw, app.getContentResolver(), uri);
                Bitmap thumb = null;
                try {
                    bmp = applyExif(bmp, orientation);
                    int w = origW > 0 ? origW : bmp.getWidth(), h = origH > 0 ? origH : bmp.getHeight();
                    int targetLonger = modelLonger(w, h);
                    byte[] sent = keepRaw ? raw : jpeg(bmp, targetLonger, 88);
                    String sentType = keepRaw ? (type.equals("image/jpg") ? "image/jpeg" : type) : "image/jpeg";
                    String sentB64 = Base64.encodeToString(sent, Base64.NO_WRAP);
                    int maxThumb = dp(64);
                    int bw = Math.max(1, bmp.getWidth()), bh = Math.max(1, bmp.getHeight());
                    float scale = Math.min(1f, (float) maxThumb / Math.max(bw, bh));
                    thumb = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bw * scale)), Math.max(1, Math.round(bh * scale)), true);
                    Chat.Attachment a = new Chat.Attachment(true, name, sentType, sentB64, null, sent.length, thumb);
                    // Reuse the compressed JPEG directly for the thread copy; only GIF/small raw PNGs get a separate preview JPEG.
                    a.shown = !keepRaw ? "data:image/jpeg;base64," + sentB64
                            : "data:image/jpeg;base64," + Base64.encodeToString(jpeg(bmp, targetLonger, 88), Base64.NO_WRAP);
                    return a;
                } finally {
                    if (thumb != bmp) bmp.recycle(); // the same bitmap when it is already thumbnail size
                }
            }
            // A file is read only when it is saved, straight into the folder: never held here.
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
            }
            return new Chat.Attachment(false, name, type, null, uri, size, null);
        } catch (OutOfMemoryError e) {
            ui.post(() -> { if (!app.isFinishing() && !app.isDestroyed()) toast("这张图片太大，读不了"); });
            return null;
        } catch (Exception e) {
            ui.post(() -> { if (!app.isFinishing() && !app.isDestroyed()) toast("这个文件读不了"); });
            return null;
        }
    }

    private static int exifOrientation(byte[] raw, android.content.ContentResolver cr, Uri uri) {
        try (InputStream in = raw != null ? new ByteArrayInputStream(raw) : cr.openInputStream(uri)) {
            if (in == null) return ExifInterface.ORIENTATION_NORMAL;
            return new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception e) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static Bitmap applyExif(Bitmap bmp, int orientation) {
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.setScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.setRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.setScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: m.setRotate(90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_90: m.setRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: m.setRotate(-90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.setRotate(270); break;
            default: return bmp;
        }
        Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        if (rotated != bmp) bmp.recycle();
        return rotated;
    }

    /** The bytes at uri, or null when there are more than max. */
    private byte[] readUpTo(Uri uri, int max) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = app.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new java.io.IOException("unreadable");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > max) return null;
            }
        }
        return out.toByteArray();
    }

    /** The longer side of a w x h picture as the model sees it: agy brings it down to 2000 px
     *  (as tried), then the API to at most 4784 visual tokens of 28 x 28 px (Claude 4.7 and later). */
    private static int modelLonger(int w, int h) {
        double s = Math.min(1, 2000.0 / Math.max(w, h));
        while (Math.ceil(w * s / 28) * Math.ceil(h * s / 28) > 4784) s *= 0.99;
        return (int) Math.round(Math.max(w, h) * s);
    }

    /** A picture as JPEG, scaled down to fit maxPx, on white (JPEG has no transparency). */
    private static byte[] jpeg(Bitmap bmp, int maxPx, int quality) {
        float scale = Math.min(1f, (float) maxPx / Math.max(bmp.getWidth(), bmp.getHeight()));
        Bitmap out = Bitmap.createBitmap(Math.max(1, Math.round(bmp.getWidth() * scale)),
                Math.max(1, Math.round(bmp.getHeight() * scale)), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(Color.WHITE);
        canvas.scale(scale, scale);
        // Filtered: unfiltered scaling drops pixels and leaves text jagged and blurred.
        canvas.drawBitmap(bmp, 0, 0, new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        out.compress(Bitmap.CompressFormat.JPEG, quality, jpeg);
        out.recycle();
        return jpeg.toByteArray();
    }
}
