package dev.zylinderscan;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Saved scans in app-private storage (no permission): files/scans/<id>/ holds scan.zip,
 * entry.json, thumb.jpg and, when the analysis drew one, overlay.jpg. entry.json is written last,
 * so a directory without it is an unfinished save and is not listed.
 */
final class ScanHistory implements HistoryStore {
    private static final String TAG = "ZylinderScan";
    static final String ZIP = "scan.zip";
    private static final String PARTIAL = ".partial";
    private static final long STALE_MS = 60 * 60_000L;

    /**
     * One saved scan. measured: at least one length is known (NaN for a side that was not found). failure: the
     * analyzer's doubts about the values, or why there is none; note: why a capture is incomplete (stopped, swing
     * too short); both may be null.
     */
    record Entry(String id, long createdAt, String name, int frames, long durationMs, boolean complete,
            boolean measured, double leftMm, double rightMm, String failure, String note,
            boolean innerLeft, double screwMm, long bytes) {
        Entry withInnerLeft(boolean inner) {
            return new Entry(id, createdAt, name, frames, durationMs, complete, measured, leftMm, rightMm,
                    failure, note, inner, screwMm, bytes);
        }
    }

    private final File root;

    ScanHistory(Context context) {
        root = root(context);
    }

    static File root(Context context) {
        return new File(context.getFilesDir(), "scans");
    }

    /** Writer thread: moves the finished ZIP into the history and writes the record. */
    Entry save(File zip, Entry draft, Bitmap overlay, Bitmap thumbnail) throws IOException {
        File dir = new File(root, Long.toString(draft.createdAt()));
        for (int i = 1; dir.exists(); i++) dir = new File(root, draft.createdAt() + "-" + i);
        if (!dir.mkdirs()) throw new IOException("Could not create " + dir);
        try {
            Files.move(zip.toPath(), new File(dir, ZIP).toPath(), StandardCopyOption.REPLACE_EXISTING);
            if (overlay != null) writeJpeg(overlay, new File(dir, "overlay.jpg"), 90);
            if (thumbnail != null) writeJpeg(thumbnail, new File(dir, "thumb.jpg"), 85);
            Entry entry = new Entry(dir.getName(), draft.createdAt(), draft.name(), draft.frames(),
                    draft.durationMs(), draft.complete(), draft.measured(), draft.leftMm(), draft.rightMm(),
                    draft.failure(), draft.note(), draft.innerLeft(), draft.screwMm(), size(dir));
            writeRecord(dir, entry);
            return entry;
        } catch (IOException | RuntimeException e) {
            deleteTree(dir);
            throw e;
        }
    }

    /**
     * The ZIP of a running capture. It is written next to the history (not in the cache) so the system
     * counts the moved file as app data; a capture that never finished is removed by list().
     */
    File partialFile() throws IOException {
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Could not create " + root);
        return File.createTempFile("capture-", PARTIAL, root);
    }

    @Override public List<Entry> list() {
        List<Entry> entries = new ArrayList<>();
        File[] files = root.listFiles();
        if (files == null) return entries;
        long stale = System.currentTimeMillis() - STALE_MS;
        for (File dir : files) {
            File record = new File(dir, "entry.json");
            if (!dir.isDirectory() || !record.isFile()) {
                // Left behind by a crash during a capture or a save.
                if (dir.lastModified() < stale && (dir.isDirectory() || dir.getName().endsWith(PARTIAL))) deleteTree(dir);
                continue;
            }
            try {
                entries.add(fromJson(dir.getName(), new JSONObject(
                        new String(Files.readAllBytes(record.toPath()), StandardCharsets.UTF_8))));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Unreadable history entry " + dir.getName(), e);
            }
        }
        entries.sort((a, b) -> Long.compare(b.createdAt(), a.createdAt()));
        return entries;
    }

    @Override public Bitmap thumbnail(Entry entry) {
        return BitmapFactory.decodeFile(new File(dir(entry), "thumb.jpg").getPath());
    }

    @Override public Bitmap overlay(Entry entry) {
        return BitmapFactory.decodeFile(new File(dir(entry), "overlay.jpg").getPath());
    }

    @Override public void delete(Entry entry) {
        deleteTree(dir(entry));
    }

    @Override public void update(Entry entry) {
        try {
            writeRecord(dir(entry), entry);
        } catch (IOException e) {
            Log.w(TAG, "History entry " + entry.id() + " not updated", e);
        }
    }

    @Override public Uri shareUri(Entry entry) {
        return ScanProvider.uri(entry.id(), entry.name());
    }

    private File dir(Entry entry) {
        return new File(root, entry.id());
    }

    private static void writeRecord(File dir, Entry entry) throws IOException {
        File temporary = new File(dir, "entry.json.tmp");
        try {
            Files.write(temporary.toPath(), toJson(entry).toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        Files.move(temporary.toPath(), new File(dir, "entry.json").toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }

    private static void writeJpeg(Bitmap bitmap, File file, int quality) throws IOException {
        try (OutputStream out = Files.newOutputStream(file.toPath())) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw new IOException("JPEG failed");
        }
    }

    private static long size(File dir) {
        long bytes = 0;
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) bytes += file.length();
        return bytes;
    }

    private static void deleteTree(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) file.delete();
        dir.delete();
    }

    private static JSONObject toJson(Entry e) throws JSONException {
        return new JSONObject().put("createdAt", e.createdAt()).put("name", e.name()).put("frames", e.frames())
                .put("durationMs", e.durationMs()).put("complete", e.complete()).put("measured", e.measured())
                .put("leftMm", e.measured() && Double.isFinite(e.leftMm()) ? e.leftMm() : JSONObject.NULL)
                .put("rightMm", e.measured() && Double.isFinite(e.rightMm()) ? e.rightMm() : JSONObject.NULL)
                .put("failure", e.failure() == null ? JSONObject.NULL : e.failure())
                .put("note", e.note() == null ? JSONObject.NULL : e.note())
                .put("innerLeft", e.innerLeft()).put("screwMm", e.screwMm()).put("bytes", e.bytes());
    }

    /** A length or NaN (null: not measured, or that side alone was not found). */
    private static double mm(JSONObject o, String key) throws JSONException {
        return o.isNull(key) ? Double.NaN : o.getDouble(key);
    }

    private static Entry fromJson(String id, JSONObject o) throws JSONException {
        boolean measured = o.getBoolean("measured");
        return new Entry(id, o.getLong("createdAt"), o.getString("name"), o.getInt("frames"),
                o.getLong("durationMs"), o.getBoolean("complete"), measured,
                mm(o, "leftMm"), mm(o, "rightMm"),
                o.isNull("failure") ? null : o.getString("failure"), o.isNull("note") ? null : o.getString("note"),
                o.optBoolean("innerLeft", true), o.optDouble("screwMm", Double.NaN), o.optLong("bytes"));
    }
}
