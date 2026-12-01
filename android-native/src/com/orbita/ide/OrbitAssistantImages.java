package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class OrbitAssistantImages {
    private static final int SIDE = 1440;
    private static final int BYTES = 560_000;
    private final OrbitAssistantView owner;
    private final Activity activity;
    private final OrbitAssistantViewVisual ui;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap image) { return image.getAllocationByteCount(); }
    };
    private Consumer<Item> picker;
    private File cameraFile;

    static final class Item {
        final String id;
        final Bitmap thumbnail;
        final String encoded;

        Item(Bitmap thumbnail, String encoded) {
            this.id = UUID.randomUUID().toString();
            this.thumbnail = thumbnail;
            this.encoded = encoded;
        }

        JSONObject payload() { return OrbitAssistantView.json("mime", "image/jpeg", "data", encoded); }
    }

    OrbitAssistantImages(OrbitAssistantView owner) {
        this.owner = owner;
        activity = owner.activity;
        ui = owner.ui;
    }

    void close() {
        worker.shutdownNow();
        if (cameraFile != null) cameraFile.delete();
    }

    void gallery(Consumer<Item> callback) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        launch(intent, OrbitActivityRequests.GALLERY, callback);
    }

    void camera(Consumer<Item> callback) {
        File directory = new File(activity.getCacheDir(), "orbita-camera");
        if (!directory.isDirectory() && !directory.mkdirs()) { owner.toast(localized(R.string.camera_unavailable)); return; }
        cameraFile = new File(directory, UUID.randomUUID() + ".jpg");
        Uri uri = Uri.parse("content://" + activity.getPackageName() + ".orbita.camera/" + cameraFile.getName());
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri(localized(R.string.photo_for_orbita_ide), uri));
        if (!launch(intent, OrbitActivityRequests.CAMERA, callback)) { cameraFile.delete(); cameraFile = null; }
    }

    private boolean launch(Intent intent, int request, Consumer<Item> callback) {
        try {
            picker = callback;
            activity.startActivityForResult(intent, request);
            return true;
        } catch (RuntimeException error) {
            picker = null;
            owner.toast(localized(R.string.android_has_not_found_an_application_for));
            return false;
        }
    }

    void paste(Consumer<Item> callback) {
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        ClipData data = clipboard == null ? null : clipboard.getPrimaryClip();
        if (data == null || data.getItemCount() == 0 || data.getItemAt(0).getUri() == null) {
            owner.toast(localized(R.string.the_clipboard_does_not_contain_an_image));
            return;
        }
        decode(data.getItemAt(0).getUri(), callback);
    }

    boolean handleResult(int request, int result, Intent data) {
        if (request != OrbitActivityRequests.GALLERY && request != OrbitActivityRequests.CAMERA) return false;
        Consumer<Item> callback = picker;
        picker = null;
        if (request == OrbitActivityRequests.CAMERA) {
            File file = cameraFile;
            cameraFile = null;
            if (result == Activity.RESULT_OK && callback != null && file != null) {
                worker.execute(() -> {
                    try { deliver(read(Uri.fromFile(file)), callback); }
                    catch (Exception error) { failure(); }
                    finally { file.delete(); }
                });
            } else if (file != null) file.delete();
            return true;
        }
        if (result != Activity.RESULT_OK || callback == null || data == null) return true;
        if (data.getClipData() != null) {
            for (int i = 0; i < Math.min(4, data.getClipData().getItemCount()); i++)
                decode(data.getClipData().getItemAt(i).getUri(), callback);
        } else decode(data.getData(), callback);
        return true;
    }

    private void decode(Uri uri, Consumer<Item> callback) {
        if (uri == null || !"content".equals(uri.getScheme())) {
            failure();
            return;
        }
        worker.execute(() -> {
            try { deliver(read(uri), callback); }
            catch (Exception error) { failure(); }
        });
    }

    private Bitmap read(Uri uri) throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(activity.getContentResolver(), uri),
                    (decoder, info, source) -> {
                        int width = info.getSize().getWidth(), height = info.getSize().getHeight();
                        float scale = Math.min(1f, SIDE / (float) Math.max(width, height));
                        decoder.setTargetSize(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)));
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    });
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(input, null, options);
        }
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > SIDE * 2)
            options.inSampleSize *= 2;
        try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
            return BitmapFactory.decodeStream(input, null, options);
        }
    }

    void capture(Bitmap bitmap, Consumer<Item> callback) {
        worker.execute(() -> deliver(bitmap, callback));
    }

    private void deliver(Bitmap image, Consumer<Item> callback) {
        if (image == null) { failure(); return; }
        Bitmap output = fit(image, SIDE);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int quality : new int[]{85, 73, 61, 49}) {
            data.reset();
            output.compress(Bitmap.CompressFormat.JPEG, quality, data);
            if (data.size() <= BYTES) break;
        }
        if (data.size() > BYTES) {
            data.reset();
            fit(output, 900).compress(Bitmap.CompressFormat.JPEG, 65, data);
        }
        if (data.size() <= 0 || data.size() > BYTES) { failure(); return; }
        Item item = new Item(fit(output, 320), Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP));
        cache.put(item.id, output);
        activity.runOnUiThread(() -> { if (!activity.isDestroyed()) callback.accept(item); });
    }

    private static Bitmap fit(Bitmap image, int side) {
        float scale = Math.min(1f, side / (float) Math.max(image.getWidth(), image.getHeight()));
        if (scale == 1) return image;
        return Bitmap.createScaledBitmap(image, Math.max(1, Math.round(image.getWidth() * scale)),
                Math.max(1, Math.round(image.getHeight() * scale)), true);
    }

    private void failure() { activity.runOnUiThread(() -> owner.toast(localized(R.string.this_image_could_not_be_prepared))); }

    void load(Item item, Consumer<Bitmap> callback) {
        Bitmap cached = cache.get(item.id);
        if (cached != null) { callback.accept(cached); return; }
        worker.execute(() -> {
            byte[] data = Base64.decode(item.encoded, Base64.DEFAULT);
            Bitmap image = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (image == null) return;
            cache.put(item.id, image);
            activity.runOnUiThread(() -> { if (!activity.isDestroyed()) callback.accept(image); });
        });
    }

    void load(String id, Consumer<Bitmap> callback) {
        Bitmap cached = cache.get(id);
        if (cached != null) { callback.accept(cached); return; }
        owner.request("chat.image.get", OrbitAssistantView.json("id", id), result -> worker.execute(() -> {
            try {
                byte[] bytes = Base64.decode(result.optString("data"), Base64.DEFAULT);
                Bitmap image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (image == null) return;
                cache.put(id, image);
                activity.runOnUiThread(() -> { if (!activity.isDestroyed()) callback.accept(image); });
            } catch (IllegalArgumentException ignored) { }
        }), error -> { });
    }

    void show(View source, Bitmap image) {
        if (image == null) return;
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(OrbitAssistantViewVisual.BG);
        ImageView photo = new ImageView(activity);
        photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        photo.setImageBitmap(image);
        root.addView(photo, new FrameLayout.LayoutParams(-1, -1));
        View close = ui.iconButton("close", localized(R.string.close_image), 20, dialog::dismiss);
        FrameLayout.LayoutParams closePosition = new FrameLayout.LayoutParams(ui.dp(45), ui.dp(45), Gravity.TOP | Gravity.RIGHT);
        closePosition.setMargins(0, ui.dp(22), ui.dp(16), 0);
        root.addView(close, closePosition);
        dialog.setContentView(root);
        dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        dialog.getWindow().setLayout(-1, -1);
        dialog.show();
        boolean animate = android.animation.ValueAnimator.areAnimatorsEnabled();
        if (animate) photo.post(() -> {
            int[] from = new int[2], to = new int[2];
            source.getLocationOnScreen(from);
            root.getLocationOnScreen(to);
            float start = Math.max(.12f, Math.min(.9f, source.getWidth() / (float) photo.getWidth()));
            photo.setScaleX(start);
            photo.setScaleY(start);
            photo.setTranslationX(from[0] - to[0] + source.getWidth() * .5f - photo.getWidth() * .5f);
            photo.setTranslationY(from[1] - to[1] + source.getHeight() * .5f - photo.getHeight() * .5f);
            photo.setAlpha(.65f);
            photo.animate().translationX(0).translationY(0).scaleX(1).scaleY(1).alpha(1)
                    .setInterpolator(OrbitAssistantViewVisual.SPRING).setDuration(300).start();
        });
        float[] down = new float[2], pan = new float[2], zoom = {1f};
        ScaleGestureDetector magnify = new ScaleGestureDetector(activity, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                zoom[0] = Math.max(1f, Math.min(4f, zoom[0] * detector.getScaleFactor()));
                photo.setScaleX(zoom[0]);
                photo.setScaleY(zoom[0]);
                if (zoom[0] == 1) { photo.setTranslationX(0); photo.setTranslationY(0); }
                return true;
            }
        });
        photo.setOnTouchListener((view, event) -> {
            magnify.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = event.getRawX(); down[1] = event.getRawY();
                    pan[0] = photo.getTranslationX(); pan[1] = photo.getTranslationY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (magnify.isInProgress()) return true;
                    if (zoom[0] > 1f) {
                        photo.setTranslationX(pan[0] + event.getRawX() - down[0]);
                        photo.setTranslationY(pan[1] + event.getRawY() - down[1]);
                    } else photo.setTranslationY(Math.max(0, event.getRawY() - down[1]));
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (zoom[0] == 1f) {
                        if (photo.getTranslationY() > ui.dp(100)) dialog.dismiss();
                        else if (animate) photo.animate().translationY(0).setDuration(200)
                                .setInterpolator(OrbitAssistantViewVisual.SPRING).start();
                        else photo.setTranslationY(0);
                    }
                    return true;
                default: return true;
            }
        });
    }

    public static final class CameraProvider extends ContentProvider {
        @Override public boolean onCreate() { return true; }

        private File file(Uri uri) throws FileNotFoundException {
            String name = uri.getLastPathSegment();
            if (getContext() == null || name == null || !name.matches("[a-f0-9-]{36}\\.jpg"))
                throw new FileNotFoundException();
            return new File(new File(getContext().getCacheDir(), "orbita-camera"), name);
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode));
        }

        @Override public String getType(Uri uri) { return "image/jpeg"; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
            try {
                File file = file(uri);
                String[] requested = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
                MatrixCursor result = new MatrixCursor(requested);
                ArrayList<Object> row = new ArrayList<>();
                for (String column : requested)
                    row.add(OpenableColumns.DISPLAY_NAME.equals(column) ? file.getName()
                            : OpenableColumns.SIZE.equals(column) ? file.length() : null);
                result.addRow(row);
                return result;
            } catch (FileNotFoundException error) { return null; }
        }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    }
}
