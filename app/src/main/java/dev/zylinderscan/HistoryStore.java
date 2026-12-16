package dev.zylinderscan;

import android.graphics.Bitmap;
import android.net.Uri;
import java.util.List;

/** Storage behind the history screen; the demo mode uses an in-memory one. Called off the UI thread. */
interface HistoryStore {
    List<ScanHistory.Entry> list();

    Bitmap thumbnail(ScanHistory.Entry entry);

    Bitmap overlay(ScanHistory.Entry entry);

    void delete(ScanHistory.Entry entry);

    void update(ScanHistory.Entry entry);

    /** Content URI for sharing the ZIP, or null when there is no file (demo). */
    Uri shareUri(ScanHistory.Entry entry);
}
