package com.example.conv;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfDocument;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.widget.Button;
import android.widget.Toast;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class MainActivity extends Activity {

    private static final int REQ_PICK_IMAGES = 1;
    private static final int REQ_PICK_PDF = 2;
    private static final int REQ_PICK_PDFS = 3;
    private static final int REQ_SAVE = 4;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private byte[] pendingData;
    private String pendingName = "out";
    private String pendingMime = "application/octet-stream";

    private Button btnImg2Pdf, btnPdf2Img, btnMerge;

    interface Job { Result run() throws Exception; }

    static class Result {
        byte[] data; String name; String mime;
        Result(byte[] d, String n, String m) { data = d; name = n; mime = m; }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        PDFBoxResourceLoader.init(getApplicationContext());

        btnImg2Pdf = findViewById(R.id.btnImg2Pdf);
        btnPdf2Img = findViewById(R.id.btnPdf2Img);
        btnMerge = findViewById(R.id.btnMerge);

        btnImg2Pdf.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(i, REQ_PICK_IMAGES);
        });

        btnPdf2Img.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/pdf");
            startActivityForResult(i, REQ_PICK_PDF);
        });

        btnMerge.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/pdf");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(i, REQ_PICK_PDFS);
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode == REQ_SAVE) {
            try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                if (os == null) throw new Exception("无法打开输出文件");
                os.write(pendingData);
                toast("已保存");
            } catch (Exception e) {
                toast("保存失败: " + e.getMessage());
            } finally {
                pendingData = null;
            }
            return;
        }

        List<Uri> uris = collect(data);
        if (uris.isEmpty()) return;

        if (requestCode == REQ_PICK_IMAGES) {
            runJob(() -> imagesToPdf(uris), "正在生成 PDF…");
        } else if (requestCode == REQ_PICK_PDF) {
            runJob(() -> pdfToImagesZip(uris.get(0)), "正在导出图片…");
        } else if (requestCode == REQ_PICK_PDFS) {
            runJob(() -> mergePdfs(uris), "正在合并 PDF…");
        }
    }

    private List<Uri> collect(Intent data) {
        List<Uri> list = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                list.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            list.add(data.getData());
        }
        return list;
    }

    private void runJob(Job job, String msg) {
        setBusy(false);
        toast(msg);
        executor.execute(() -> {
            try {
                Result r = job.run();
                runOnUiThread(() -> {
                    setBusy(true);
                    pendingData = r.data;
                    pendingName = r.name;
                    pendingMime = r.mime;
                    startSave();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    setBusy(true);
                    toast("失败: " + e.getMessage());
                });
            }
        });
    }

    private void startSave() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(pendingMime);
        i.putExtra(Intent.EXTRA_TITLE, pendingName);
        startActivityForResult(i, REQ_SAVE);
    }

    private void setBusy(boolean enabled) {
        btnImg2Pdf.setEnabled(enabled);
        btnPdf2Img.setEnabled(enabled);
        btnMerge.setEnabled(enabled);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private Bitmap loadBitmap(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        int sample = 1;
        int maxDim = 2480;
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            return BitmapFactory.decodeStream(in, null, opts);
        }
    }

    private Result imagesToPdf(List<Uri> uris) throws Exception {
        PdfDocument doc = new PdfDocument();
        int pageNum = 1;
        for (Uri uri : uris) {
            Bitmap bmp = loadBitmap(uri);
            if (bmp == null) continue;

            PdfDocument.PageInfo info =
                    new PdfDocument.PageInfo.Builder(595, 842, pageNum++).create();
            PdfDocument.Page page = doc.startPage(info);
            Canvas canvas = page.getCanvas();
            canvas.drawColor(Color.WHITE);

            float scale = Math.min(595f / bmp.getWidth(), 842f / bmp.getHeight());
            float w = bmp.getWidth() * scale;
            float h = bmp.getHeight() * scale;
            float left = (595f - w) / 2f;
            float top = (842f - h) / 2f;
            canvas.drawBitmap(bmp, null,
                    new android.graphics.RectF(left, top, left + w, top + h), null);

            doc.finishPage(page);
            bmp.recycle();
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        doc.writeTo(out);
        doc.close();
        if (pageNum == 1) throw new Exception("没有可用的图片");
        return new Result(out.toByteArray(), "images.pdf", "application/pdf");
    }

    private Result pdfToImagesZip(Uri uri) throws Exception {
        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
        PdfRenderer renderer = new PdfRenderer(pfd);

        ByteArrayOutputStream zipOut = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(zipOut);

        for (int i = 0; i < renderer.getPageCount(); i++) {
            PdfRenderer.Page page = renderer.openPage(i);
            float scale = 1240f / page.getWidth();
            int w = Math.max(1, Math.round(page.getWidth() * scale));
            int h = Math.max(1, Math.round(page.getHeight() * scale));

            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            page.close();

            ByteArrayOutputStream imgOut = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, imgOut);
            bmp.recycle();

            zos.putNextEntry(new ZipEntry(String.format("page_%03d.jpg", i + 1)));
            zos.write(imgOut.toByteArray());
            zos.closeEntry();
        }

        renderer.close();
        pfd.close();
        zos.close();

        return new Result(zipOut.toByteArray(), "pdf_images.zip", "application/zip");
    }

    private Result mergePdfs(List<Uri> uris) throws Exception {
        PDFMergerUtility merger = new PDFMergerUtility();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        merger.setDestinationStream(out);
        for (Uri uri : uris) {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) throw new Exception("无法读取文件");
            merger.addSource(in);
        }
        merger.mergeDocuments(MemoryUsageSetting.setupMainMemoryOnly());
        return new Result(out.toByteArray(), "merged.pdf", "application/pdf");
    }
}
