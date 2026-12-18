package dev.zylinderscan;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The history panel: saved scans with thumbnail, values and assignment, delete with undo and "Alle löschen".
 * File access runs on one background thread; a deleted scan is only removed from storage when the undo
 * bar disappears (or the app goes to the background).
 */
final class HistoryScreen {
    interface Listener {
        void onOpenEntry(ScanHistory.Entry entry, Bitmap overlay);

        void onCloseHistory();
    }

    private static final long UNDO_MS = 5_000;

    private final Activity activity;
    private final Listener listener;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final View panel;
    private final TextView usage;
    private final ListView list;
    private final View empty;
    private final View clear;
    private final View undo;
    private final List<ScanHistory.Entry> entries = new ArrayList<>();
    private final Map<String, Bitmap> thumbnails = new HashMap<>();
    private final Adapter adapter = new Adapter();
    private final Runnable commitPending = this::commitPending;
    private HistoryStore store;
    private ScanHistory.Entry pending;
    private int pendingIndex;
    // The pending scan was taken out of the list (deleted there), not only off the result sheet.
    private boolean pendingListed;
    private int generation;

    HistoryScreen(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        panel = activity.findViewById(R.id.history);
        usage = activity.findViewById(R.id.history_usage);
        list = activity.findViewById(R.id.history_list);
        empty = activity.findViewById(R.id.history_empty);
        clear = activity.findViewById(R.id.history_clear);
        undo = activity.findViewById(R.id.undo);
        panel.setBackground(new PaperDrawable(activity, 36));
        panel.setClipToOutline(true);
        list.setAdapter(adapter);
        activity.findViewById(R.id.history_close).setOnClickListener(view -> listener.onCloseHistory());
        clear.setOnClickListener(view -> confirmClear());
        activity.findViewById(R.id.undo_action).setOnClickListener(view -> undoDelete());
    }

    void setStore(HistoryStore store) {
        this.store = store;
    }

    HistoryStore store() {
        return store;
    }

    boolean isShown() {
        return panel.getVisibility() == View.VISIBLE;
    }

    /** Shows the panel and reloads the list from storage. */
    void show() {
        panel.setVisibility(View.VISIBLE);
        undo.setTranslationY(0);
        reload();
    }

    void hide() {
        panel.setVisibility(View.GONE);
        commitPending();
    }

    private void reload() {
        if (store == null) return;
        int run = ++generation;
        HistoryStore source = store;
        io.execute(() -> {
            List<ScanHistory.Entry> loaded = source.list();
            handler.post(() -> {
                if (run != generation) return;
                entries.clear();
                entries.addAll(loaded);
                // A scan waiting for its deletion stays hidden.
                if (pending != null) entries.removeIf(e -> e.id().equals(pending.id()));
                render();
            });
        });
    }

    private void render() {
        adapter.notifyDataSetChanged();
        boolean none = entries.isEmpty();
        empty.setVisibility(none ? View.VISIBLE : View.GONE);
        list.setVisibility(none ? View.GONE : View.VISIBLE);
        // The undo bar sits where "Alle löschen" is.
        clear.setVisibility(none || pending != null ? View.INVISIBLE : View.VISIBLE);
        long bytes = 0;
        for (ScanHistory.Entry e : entries) bytes += e.bytes();
        usage.setText(activity.getResources().getQuantityString(R.plurals.history_usage, entries.size(),
                entries.size(), megabytes(bytes)));
    }

    String megabytes(long bytes) {
        return activity.getString(R.string.size_mb, String.format(Locale.GERMANY, "%.1f", bytes / 1e6));
    }

    /** After "Seiten tauschen" on a saved scan. */
    void update(ScanHistory.Entry entry) {
        if (store == null) return;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id().equals(entry.id())) entries.set(i, entry);
        }
        HistoryStore target = store;
        io.execute(() -> target.update(entry));
    }

    private void open(ScanHistory.Entry entry) {
        HistoryStore source = store;
        io.execute(() -> {
            Bitmap overlay = source.overlay(entry);
            handler.post(() -> {
                if (isShown()) listener.onOpenEntry(entry, overlay);
            });
        });
    }

    private void delete(ScanHistory.Entry entry) {
        commitPending();
        pendingIndex = entries.indexOf(entry);
        if (pendingIndex < 0) return;
        pending = entry;
        pendingListed = true;
        entries.remove(pendingIndex);
        undo.setVisibility(View.VISIBLE);
        render();
        handler.removeCallbacks(commitPending);
        handler.postDelayed(commitPending, UNDO_MS);
    }

    private void undoDelete() {
        handler.removeCallbacks(commitPending);
        undo.setVisibility(View.GONE);
        undo.setTranslationY(0);
        if (pending == null) return;
        if (!pendingListed) {
            // Deleted from the result sheet: it was never in this list, a reload shows it again.
            pending = null;
            if (isShown()) reload();
            return;
        }
        entries.add(Math.min(pendingIndex, entries.size()), pending);
        pending = null;
        render();
    }

    /** Deletes the scan shown on the result sheet, with the same undo bar; undo keeps it in the history. */
    void deleteShown(ScanHistory.Entry entry) {
        commitPending();
        pendingIndex = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id().equals(entry.id())) {
                pendingIndex = i;
                break;
            }
        }
        pendingListed = pendingIndex >= 0;
        if (pendingListed) entries.remove(pendingIndex);
        pending = entry;
        undo.setTranslationY(0);
        undo.setVisibility(View.VISIBLE);
        if (isShown()) render();
        handler.removeCallbacks(commitPending);
        handler.postDelayed(commitPending, UNDO_MS);
    }

    /** Removes a deleted scan from storage now; also called when the app goes to the background. */
    void commitPending() {
        handler.removeCallbacks(commitPending);
        undo.setVisibility(View.GONE);
        undo.setTranslationY(0);
        if (pending == null) return;
        ScanHistory.Entry entry = pending;
        HistoryStore target = store;
        pending = null;
        thumbnails.remove(entry.id());
        io.execute(() -> target.delete(entry));
        if (isShown()) render();
    }

    private void confirmClear() {
        commitPending();
        if (entries.isEmpty()) return;
        long bytes = 0;
        for (ScanHistory.Entry e : entries) bytes += e.bytes();
        new AlertDialog.Builder(activity)
                .setTitle(R.string.history_clear_title)
                .setMessage(activity.getString(R.string.history_clear_message, megabytes(bytes)))
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.history_clear_confirm, (dialog, which) -> clearAll())
                .show();
    }

    /** Demo: the confirmation dialog without a tap. */
    void showClearDialog() {
        confirmClear();
    }

    /** Demo: one scan deleted, undo bar visible (it stays until tapped). */
    void showDeleted(int index) {
        if (index >= entries.size()) return;
        delete(entries.get(index));
        handler.removeCallbacks(commitPending);
    }

    private void clearAll() {
        List<ScanHistory.Entry> doomed = new ArrayList<>(entries);
        HistoryStore target = store;
        entries.clear();
        thumbnails.clear();
        render();
        io.execute(() -> {
            for (ScanHistory.Entry e : doomed) target.delete(e);
        });
    }

    private final class Adapter extends BaseAdapter {
        private final SimpleDateFormat date = new SimpleDateFormat("dd.MM.yyyy · HH:mm", Locale.GERMANY);

        @Override public int getCount() {
            return entries.size();
        }

        @Override public ScanHistory.Entry getItem(int position) {
            return entries.get(position);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View row, ViewGroup parent) {
            if (row == null) {
                row = activity.getLayoutInflater().inflate(R.layout.item_scan, parent, false);
                row.findViewById(R.id.item_thumb).setClipToOutline(true);
            }
            ScanHistory.Entry e = getItem(position);
            String when = date.format(e.createdAt());
            ((TextView) row.findViewById(R.id.item_date)).setText(when);
            TextView values = row.findViewById(R.id.item_values);
            TextView meta = row.findViewById(R.id.item_meta);
            String size = megabytes(e.bytes());
            if (e.measured()) {
                String lengths = activity.getString(R.string.history_values,
                        ScanScreen.wholeMm(e.leftMm()), ScanScreen.wholeMm(e.rightMm()));
                boolean uncertain = e.failure() != null || !e.complete();
                values.setText(uncertain ? activity.getString(R.string.history_uncertain, lengths) : lengths);
                values.setTextColor(activity.getColor(uncertain ? R.color.ink_error : R.color.ink));
                meta.setText(activity.getString(R.string.history_meta, activity.getString(
                        e.innerLeft() ? R.string.history_inner_left : R.string.history_inner_right), e.frames(), size));
            } else {
                values.setText(e.complete() ? R.string.history_not_measured : R.string.history_partial);
                values.setTextColor(activity.getColor(R.color.ink_error));
                meta.setText(activity.getString(R.string.history_meta_unmeasured, e.frames(), size));
            }
            ImageView thumb = row.findViewById(R.id.item_thumb);
            Bitmap bitmap = thumbnails.get(e.id());
            thumb.setImageBitmap(bitmap);
            if (bitmap == null && !thumbnails.containsKey(e.id())) loadThumbnail(e);
            View remove = row.findViewById(R.id.item_delete);
            remove.setContentDescription(activity.getString(R.string.history_delete_description, when));
            remove.setOnClickListener(view -> delete(e));
            row.setOnClickListener(view -> open(e));
            return row;
        }
    }

    private void loadThumbnail(ScanHistory.Entry e) {
        thumbnails.put(e.id(), null);
        HistoryStore source = store;
        io.execute(() -> {
            Bitmap bitmap = source.thumbnail(e);
            handler.post(() -> {
                if (!thumbnails.containsKey(e.id())) return;
                thumbnails.put(e.id(), bitmap);
                adapter.notifyDataSetChanged();
            });
        });
    }
}
