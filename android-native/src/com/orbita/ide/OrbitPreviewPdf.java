package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class OrbitPreviewPdf {
    private static final long LIMIT = 32 * 1024 * 1024;

    private final OrbitAssistantViewVisual ui;
    private final Uri address;
    private final java.util.function.Consumer<OrbitAssistantSheet> chooseFile;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private File file;
    private PdfRenderer renderer;
    private boolean closed;
    private int pageIndex;
    private int count;
    private ImageView page;
    private TextView status;
    private OrbitAssistantSheet sheet;

    private OrbitPreviewPdf(OrbitAssistantViewVisual ui, Uri address,
                           java.util.function.Consumer<OrbitAssistantSheet> chooseFile) {
        this.ui = ui;
        this.address = address;
        this.chooseFile = chooseFile;
    }

    static void show(OrbitAssistantViewVisual ui, Uri address, String title,
                     java.util.function.Consumer<OrbitAssistantSheet> chooseFile) {
        new OrbitPreviewPdf(ui, address, chooseFile).open(title);
    }

    private void open(String title) {
        LinearLayout panel = ui.column();
        LinearLayout controls = ui.row();
        controls.setGravity(Gravity.CENTER_VERTICAL);
        ui.add(controls, ui.iconButton("arrow_left", localized(R.string.back), 16, () -> move(-1)), 36, 40);
        status = ui.text(localized(R.string.preview_loading), 13, MUTED);
        status.setGravity(Gravity.CENTER);
        ui.flex(controls, status);
        ui.add(controls, ui.iconButton("arrow_right", localized(R.string.editor_find_next), 16, () -> move(1)), 36, 40);
        ui.add(controls, ui.iconButton("folder", localized(R.string.preview_choose_file), 16,
                () -> chooseFile.accept(sheet)), 36, 40);
        ui.add(panel, controls, MATCH, 42);
        page = new ImageView(ui.activity);
        page.setScaleType(ImageView.ScaleType.FIT_CENTER);
        page.setBackgroundColor(TERMINAL);
        int height = ui.activity.getResources().getConfiguration().screenHeightDp;
        ui.add(panel, page, MATCH, Math.max(200, (int) (height * .65)));
        sheet = new OrbitAssistantSheet.Builder(ui).setTitle(title).setView(panel)
                .setPositiveButton(localized(R.string.close), null).show();
        sheet.setOnDismissListener(dialog -> {
            closed = true;
            worker.execute(this::release);
            worker.shutdown();
        });
        worker.execute(() -> {
            try {
                file = File.createTempFile("orbita-preview-", ".pdf", ui.activity.getCacheDir());
                download();
                ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
                try {
                    renderer = new PdfRenderer(descriptor);
                } catch (Exception error) {
                    descriptor.close();
                    throw error;
                }
                render(0);
            } catch (Exception error) {
                release();
                ui.activity.runOnUiThread(() -> {
                    if (!closed) status.setText(localized(R.string.preview_pdf_error));
                });
            }
        });
    }

    private void download() throws Exception {
        String cookie, location;
        HttpURLConnection bootstrap = connect(new URL(address.toString()));
        try {
            if (bootstrap.getResponseCode() != 303) throw new java.io.IOException();
            cookie = bootstrap.getHeaderField("Set-Cookie");
            location = bootstrap.getHeaderField("Location");
        } finally {
            bootstrap.disconnect();
        }
        if (cookie == null || location == null || !location.startsWith("/") || location.startsWith("//"))
            throw new java.io.IOException();
        HttpURLConnection connection = connect(new URL("http", "127.0.0.1", address.getPort(), location));
        connection.setRequestProperty("Cookie", cookie.split(";", 2)[0]);
        try {
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > LIMIT) throw new java.io.IOException();
            try (InputStream source = connection.getInputStream(); FileOutputStream output = new FileOutputStream(file)) {
                byte[] bytes = new byte[64 * 1024];
                long total = 0;
                int size;
                while ((size = source.read(bytes)) != -1) {
                    total += size;
                    if (total > LIMIT) throw new java.io.IOException();
                    output.write(bytes, 0, size);
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection connect(URL url) throws java.io.IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        return connection;
    }

    private void move(int offset) {
        int next = pageIndex + offset;
        if (next < 0 || next >= count) return;
        pageIndex = next;
        worker.execute(() -> {
            try { render(next); }
            catch (RuntimeException error) {
                ui.activity.runOnUiThread(() -> { if (!closed) status.setText(localized(R.string.preview_pdf_error)); });
            }
        });
    }

    private void render(int index) {
        int pages = renderer.getPageCount();
        try (PdfRenderer.Page source = renderer.openPage(index)) {
            float scale = Math.min(1500f / source.getWidth(), 1700f / source.getHeight());
            Bitmap bitmap = Bitmap.createBitmap(Math.max(1, (int) (source.getWidth() * scale)),
                    Math.max(1, (int) (source.getHeight() * scale)), Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.WHITE);
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            matrix.setScale(scale, scale);
            source.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            ui.activity.runOnUiThread(() -> {
                if (closed || pageIndex != index) { bitmap.recycle(); return; }
                count = pages;
                page.setImageBitmap(bitmap);
                status.setText((index + 1) + " / " + count);
            });
        }
    }

    private void release() {
        if (renderer != null) { renderer.close(); renderer = null; }
        if (file != null) { file.delete(); file = null; }
    }
}
