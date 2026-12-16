package dev.zylinderscan;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.method.DigitsKeyListener;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.DisplayCutout;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Renders the camera, analysis and result states of activity_scan.xml (mockup m11); holds no ARCore state. */
final class ScanScreen {
    interface Listener {
        void onStartScan(double screwMm);
        void onStopScan();
        void onCancelAnalysis();
        void onNewScan();
        void onShare(Uri uri);
    }

    /** Swing state for the UI, built on the GL thread from SweepTracker and the frame count. */
    record Sweep(float progress, float position, int step, int frames, boolean tooFast, boolean needMoreFrames) {}

    static final int MIN_FRAMES = 40;

    private enum Mode { PREPARING, READY, STARTING, RECORDING, ANALYSING, RESULT }

    private static final int[] STEP_NAMES = {R.string.step_left, R.string.step_faceplate, R.string.step_right};

    private final Activity activity;
    private final Listener listener;
    private final float density;
    private final View scrimTop;
    private final View scrimBottom;
    private final View dim;
    private final ImageView backdrop;
    private final View pill;
    private final View pillDot;
    private final TextView pillText;
    private final View[] stepDots;
    private final TextView message;
    private final GuideView guide;
    private final View controls;
    private final TextView chip;
    private final ShutterView shutter;
    private final View help;
    private final TextView counter;
    private final View analysis;
    private final DrawingView analysisDrawing;
    private final TextView cancel;
    private final View sheet;
    private final ScrollView sheetScroll;
    private final TextView stamp;
    private final TextView sheetMessage;
    private final DrawingView drawing;
    private final View swap;
    private final TextView tableTotal;
    private final TextView tableCapture;
    private final TextView tableDate;
    private final View control;
    private final View viewer;
    private final ImageView viewerImage;
    private final TextView viewerSaved;

    private Mode mode = Mode.PREPARING;
    private boolean tracking;
    private String notice;
    private String lastPill;
    private int lastGuidePercent = -1;
    private double screwMm = 9.2;
    private boolean innerLeft = true;
    private double leftMm;
    private double rightMm;
    private Uri zipUri;

    ScanScreen(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        density = activity.getResources().getDisplayMetrics().density;
        scrimTop = find(R.id.scrim_top);
        scrimBottom = find(R.id.scrim_bottom);
        dim = find(R.id.dim);
        backdrop = find(R.id.backdrop);
        pill = find(R.id.pill);
        pillDot = find(R.id.pill_dot);
        pillText = find(R.id.pill_text);
        stepDots = new View[]{find(R.id.pill_step1), find(R.id.pill_step2), find(R.id.pill_step3)};
        message = find(R.id.message);
        guide = find(R.id.guide);
        controls = find(R.id.controls);
        chip = find(R.id.chip);
        shutter = find(R.id.shutter);
        help = find(R.id.help);
        counter = find(R.id.counter);
        analysis = find(R.id.analysis);
        analysisDrawing = find(R.id.analysis_drawing);
        cancel = find(R.id.cancel);
        sheet = find(R.id.sheet);
        sheetScroll = find(R.id.sheet_scroll);
        stamp = find(R.id.stamp);
        sheetMessage = find(R.id.sheet_message);
        drawing = find(R.id.drawing);
        swap = find(R.id.swap);
        tableTotal = find(R.id.table_total);
        tableCapture = find(R.id.table_capture);
        tableDate = find(R.id.table_date);
        control = find(R.id.control);
        viewer = find(R.id.viewer);
        viewerImage = find(R.id.viewer_image);
        viewerSaved = find(R.id.viewer_saved);

        guide.setBackground(new PaperDrawable(activity, 22));
        analysis.setBackground(new PaperDrawable(activity, 26));
        sheet.setBackground(new PaperDrawable(activity, 36));
        sheet.setClipToOutline(true);
        viewerImage.setClipToOutline(true);
        analysisDrawing.setCompact(true);
        for (DrawingView view : new DrawingView[]{drawing, analysisDrawing}) {
            view.setLabels(activity.getString(R.string.badge_inner), activity.getString(R.string.badge_outer));
        }

        shutter.setOnClickListener(view -> onShutter());
        chip.setOnClickListener(view -> openScrewEditor());
        help.setOnClickListener(view -> showHelp());
        cancel.setOnClickListener(view -> listener.onCancelAnalysis());
        swap.setOnClickListener(view -> {
            innerLeft = !innerLeft;
            renderMeasured();
        });
        find(R.id.new_scan).setOnClickListener(view -> listener.onNewScan());
        find(R.id.share).setOnClickListener(view -> listener.onShare(zipUri));
        control.setOnClickListener(view -> openControlImage());
        find(R.id.viewer_close).setOnClickListener(view -> closeControlImage());

        applyInsets(find(R.id.root));
        updateChip();
        showIdle(activity.getString(R.string.guide_camera_starting));
    }

    @SuppressWarnings("unchecked")
    private <T extends View> T find(int id) {
        return (T) activity.findViewById(id);
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    /** Edge to edge: the camera fills the screen; pill, controls, cards and sheet keep clear of bars and cutouts. */
    private void applyInsets(View root) {
        if (Build.VERSION.SDK_INT >= 30) {
            activity.getWindow().setDecorFitsSystemWindows(false);
        } else {
            root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
                DisplayCutout cutout = insets.getDisplayCutout();
                if (cutout != null) {
                    left = Math.max(left, cutout.getSafeInsetLeft());
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.max(right, cutout.getSafeInsetRight());
                }
            }
            layoutStack(left, top, right, bottom);
            return insets;
        });
    }

    private void layoutStack(int left, int top, int right, int bottom) {
        var res = activity.getResources();
        int controlsBottom = bottom + res.getDimensionPixelSize(R.dimen.controls_bottom_gap);
        int guideBottom = controlsBottom + res.getDimensionPixelSize(R.dimen.controls_height)
                + res.getDimensionPixelSize(R.dimen.stack_gap);
        margins(pill, left + dp(16), top + res.getDimensionPixelSize(R.dimen.pill_top_gap), right + dp(16), 0);
        margins(controls, left, 0, right, controlsBottom);
        margins(guide, 0, 0, 0, guideBottom);
        margins(message, left + dp(24), 0, right + dp(24), guideBottom + res.getDimensionPixelSize(R.dimen.guide_height) + dp(12));
        margins(cancel, 0, 0, 0, controlsBottom + dp(8));
        margins(analysis, left + dp(24), top + res.getDimensionPixelSize(R.dimen.sheet_top_gap), right + dp(24), controlsBottom + dp(72));
        margins(sheet, left + dp(10), top + res.getDimensionPixelSize(R.dimen.sheet_top_gap), right + dp(10), bottom + dp(10));
        viewer.setPadding(left, top + dp(8), right, bottom);
    }

    private static void margins(View view, int left, int top, int right, int bottom) {
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
        params.setMargins(left, top, right, bottom);
        view.setLayoutParams(params);
    }

    /** Persistent hint (e.g. camera resolution too low) shown while idle. */
    void setNotice(String text) {
        notice = text;
        if (mode == Mode.PREPARING || mode == Mode.READY) showIdle(null);
    }

    void setTracking(boolean ready) {
        tracking = ready;
        if (mode == Mode.PREPARING || mode == Mode.READY) showIdle(null);
    }

    /** Demo builds: a still scene instead of the camera preview. */
    void setBackdrop(Bitmap bitmap) {
        backdrop.setImageBitmap(bitmap);
        backdrop.setVisibility(bitmap == null ? View.GONE : View.VISIBLE);
    }

    /** Ready or preparing, depending on tracking; message replaces the default hint. */
    void showIdle(String text) {
        mode = tracking ? Mode.READY : Mode.PREPARING;
        showLayer(Mode.READY);
        if (tracking) setPill(R.color.dot_ready, str(R.string.pill_ready), str(R.string.pill_ready_hint), 0, false);
        else setPill(R.color.dot_searching, str(R.string.pill_searching), str(R.string.pill_searching_hint), -1, false);
        if (text == null) text = notice != null ? notice : tracking ? null : str(R.string.guide_prepare);
        showMessage(text);
        guide.showReady();
        guide.setContentDescription(str(R.string.guide_description_ready));
        lastGuidePercent = -1;
        shutter.showStart();
        shutter.setEnabled(tracking);
        shutter.setContentDescription(str(R.string.action_start));
        chip.setEnabled(true);
        help.setVisibility(View.VISIBLE);
        counter.setVisibility(View.GONE);
    }

    void showStarting() {
        mode = Mode.STARTING;
        showMessage(null);
        setPill(R.color.dot_recording, str(R.string.pill_starting), null, 0, true);
        shutter.setEnabled(false);
        chip.setEnabled(false);
    }

    /** Called about 15 times per second while recording. */
    void showRecording(Sweep s) {
        if (mode != Mode.RECORDING) {
            mode = Mode.RECORDING;
            showLayer(Mode.RECORDING);
            showMessage(null);
            help.setVisibility(View.GONE);
            counter.setVisibility(View.VISIBLE);
            chip.setEnabled(false);
            shutter.setEnabled(true);
            shutter.setContentDescription(str(R.string.action_stop));
        }
        int step = Math.min(2, s.step());
        String stepText = activity.getString(R.string.pill_step, step + 1, str(STEP_NAMES[step]));
        if (s.tooFast()) {
            setPill(R.color.dot_recording, str(R.string.pill_too_fast), stepText, step, true);
        } else if (s.needMoreFrames()) {
            setPill(R.color.dot_recording, str(R.string.pill_more_frames),
                    activity.getString(R.string.pill_more_frames_hint, Math.max(0, MIN_FRAMES - s.frames())), step, true);
        } else {
            setPill(R.color.dot_recording, stepText, str(R.string.pill_step_hint), step, true);
        }
        guide.showSweep(s.progress(), s.position(), s.progress() >= 1 ? 3 : step);
        shutter.showRecording(s.progress());
        int percent = Math.round(s.progress() * 10) * 10;
        if (percent != lastGuidePercent) {
            lastGuidePercent = percent;
            guide.setContentDescription(activity.getString(R.string.guide_description, percent));
        }
        SpannableStringBuilder text = new SpannableStringBuilder(Integer.toString(s.frames()));
        int start = text.length();
        text.append('/').append(Integer.toString(MIN_FRAMES));
        text.setSpan(new ForegroundColorSpan(activity.getColor(R.color.on_glass_muted)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        start = text.length();
        text.append('\n').append(str(R.string.counter_unit));
        text.setSpan(new RelativeSizeSpan(0.8f), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(activity.getColor(R.color.on_glass_muted)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        counter.setText(text);
        counter.setContentDescription(activity.getString(R.string.counter_description, s.frames(), MIN_FRAMES));
    }

    /** An incomplete capture is being written; no analysis follows. */
    void showSaving(int frames) {
        mode = Mode.STARTING;
        setPill(R.color.dot_analysing, str(R.string.pill_saving), activity.getString(R.string.pill_frames, frames), 3, false);
        shutter.setEnabled(false);
    }

    void showAnalysing(int frames) {
        mode = Mode.ANALYSING;
        showLayer(Mode.ANALYSING);
        setPill(R.color.dot_analysing, str(R.string.pill_analysing), activity.getString(R.string.pill_frames, frames), 3, false);
        analysisDrawing.showPending(screwLabel());
    }

    /** partialMessage explains an incomplete capture (stopped or swing too short); null for a complete one. */
    void showResult(boolean complete, ScanArchive.Result r, long durationMs, String partialMessage) {
        mode = Mode.RESULT;
        showLayer(Mode.RESULT);
        CylinderAnalyzer.Measurement m = r.measurement();
        boolean valid = m != null && m.ok() && Double.isFinite(m.leftMm()) && Double.isFinite(m.rightMm());
        int seconds = (int) Math.round(durationMs / 1000.0);
        String framesTime = activity.getString(R.string.pill_frames_time, r.frames(), seconds);
        if (valid) setPill(R.color.dot_ready, str(R.string.pill_done), framesTime, 3, false);
        else if (!complete) setPill(R.color.dot_searching, str(R.string.pill_stopped), framesTime, 3, false);
        else setPill(R.color.dot_searching, str(R.string.pill_failed), framesTime, 3, false);

        int stampColor = activity.getColor(valid ? R.color.ink_blue : R.color.ink_error);
        stamp.setText(valid ? R.string.stamp_measured : complete ? R.string.stamp_failed : R.string.stamp_partial);
        stamp.setTextColor(stampColor);
        ((GradientDrawable) stamp.getBackground().mutate()).setStroke(dp(1.5f), stampColor);

        if (valid) {
            sheetMessage.setVisibility(View.GONE);
            leftMm = m.leftMm();
            rightMm = m.rightMm();
            innerLeft = true;
            renderMeasured();
        } else {
            String failure = m == null || m.failure() == null ? "" : m.failure().trim();
            String text;
            if (!complete) text = partialMessage;
            else if (m == null) text = str(R.string.error_not_saved);
            else if (m.ok() || failure.isEmpty()) text = str(R.string.result_no_values);
            else text = activity.getString(R.string.result_failed, failure);
            sheetMessage.setText(text);
            sheetMessage.setVisibility(View.VISIBLE);
            drawing.showEmpty(screwLabel());
            drawing.setContentDescription(str(R.string.drawing_description_empty));
            tableTotal.setText("–");
        }
        swap.setVisibility(valid ? View.VISIBLE : View.GONE);
        tableCapture.setText(framesTime);
        tableDate.setText(new SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY).format(new Date()));
        viewerImage.setImageBitmap(r.overlay());
        viewerSaved.setText(activity.getString(R.string.saved, ScanArchive.DOWNLOAD_PATH + "/" + r.name()));
        control.setVisibility(r.overlay() == null ? View.INVISIBLE : View.VISIBLE);
        zipUri = r.uri();
        sheetScroll.scrollTo(0, 0);
    }

    /** Left and right stay in place; "Seiten tauschen" only moves the Innen/Außen badges. */
    private void renderMeasured() {
        long left = Math.round(leftMm * 10);
        long right = Math.round(rightMm * 10);
        drawing.showMeasured(tenths(left), tenths(right), innerLeft, screwLabel());
        String inner = str(R.string.badge_inner);
        String outer = str(R.string.badge_outer);
        drawing.setContentDescription(activity.getString(R.string.drawing_description,
                innerLeft ? inner : outer, tenths(left), innerLeft ? outer : inner, tenths(right)));
        // The total uses the shown (rounded) values so the numbers add up.
        tableTotal.setText(activity.getString(R.string.value_mm, tenths(left + right)));
    }

    /** Shows the views of one stage: camera controls, analysis card or result sheet. */
    private void showLayer(Mode stage) {
        boolean camera = stage != Mode.ANALYSING && stage != Mode.RESULT;
        int cameraVisible = camera ? View.VISIBLE : View.GONE;
        guide.setVisibility(cameraVisible);
        controls.setVisibility(cameraVisible);
        scrimTop.setVisibility(View.VISIBLE);
        scrimBottom.setVisibility(cameraVisible);
        dim.setVisibility(camera ? View.GONE : View.VISIBLE);
        analysis.setVisibility(stage == Mode.ANALYSING ? View.VISIBLE : View.GONE);
        cancel.setVisibility(stage == Mode.ANALYSING ? View.VISIBLE : View.GONE);
        sheet.setVisibility(stage == Mode.RESULT ? View.VISIBLE : View.GONE);
        if (!camera) showMessage(null);
        if (stage != Mode.RESULT) closeControlImage();
    }

    private void showMessage(String text) {
        message.setText(text);
        message.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    /** Dot colour, bold state and muted hint; currentStep -1 none, 0..2 current, 3 all done. */
    private void setPill(int dotColor, String state, String hint, int currentStep, boolean recording) {
        String plain = hint == null ? state : state + " · " + hint;
        if (!plain.equals(lastPill)) {
            lastPill = plain;
            SpannableString text = new SpannableString(plain);
            text.setSpan(new StyleSpan(Typeface.BOLD), 0, state.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (hint != null) {
                int start = state.length() + 1;
                text.setSpan(new ForegroundColorSpan(activity.getColor(R.color.on_glass_muted)), start, plain.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                text.setSpan(new TypefaceSpan("sans-serif"), start, plain.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            pillText.setText(text);
            pill.setContentDescription(plain);
        }
        int color = activity.getColor(dotColor);
        GradientDrawable halo = oval(GuideView.withAlpha(color, 0.3f));
        LayerDrawable dot = new LayerDrawable(new Drawable[]{halo, oval(color)});
        dot.setLayerInset(1, dp(3), dp(3), dp(3), dp(3));
        pillDot.setBackground(dot);
        for (int i = 0; i < stepDots.length; i++) {
            boolean current = i == currentStep;
            int fill = current && recording ? activity.getColor(R.color.dot_recording)
                    : current || i < currentStep ? 0xFFFFFFFF : 0x4DFFFFFF;
            GradientDrawable bar = new GradientDrawable();
            bar.setCornerRadius(dp(3));
            bar.setColor(fill);
            stepDots[i].setBackground(bar);
            ViewGroup.LayoutParams params = stepDots[i].getLayoutParams();
            int width = dp(current ? 16 : 6);
            if (params.width != width) {
                params.width = width;
                stepDots[i].setLayoutParams(params);
            }
        }
    }

    private static GradientDrawable oval(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private void onShutter() {
        if (mode == Mode.READY) listener.onStartScan(screwMm);
        else if (mode == Mode.RECORDING) listener.onStopScan();
    }

    void showHelp() {
        new AlertDialog.Builder(activity)
                .setTitle(R.string.help_title)
                .setMessage(R.string.help_text)
                .setPositiveButton(R.string.action_understood, null)
                .show();
    }

    void openControlImage() {
        if (viewerImage.getDrawable() == null) return;
        viewer.setVisibility(View.VISIBLE);
        find(R.id.viewer_close).requestFocus();
    }

    private void closeControlImage() {
        viewer.setVisibility(View.GONE);
    }

    /** Back closes the control image first. */
    boolean onBack() {
        if (viewer.getVisibility() != View.VISIBLE) return false;
        closeControlImage();
        return true;
    }

    void openScrewEditor() {
        if (mode != Mode.READY && mode != Mode.PREPARING) return;
        View content = activity.getLayoutInflater().inflate(R.layout.dialog_screw, null);
        EditText input = content.findViewById(R.id.screw_input);
        View field = content.findViewById(R.id.screw_field);
        TextView helper = content.findViewById(R.id.screw_helper);
        input.setKeyListener(DigitsKeyListener.getInstance("0123456789,."));
        input.setRawInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setText(format(screwMm));
        input.setSelection(input.length());
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.screw_label)
                .setView(content)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_apply, null)
                .create();
        Runnable apply = () -> {
            Integer error = null;
            try {
                Double mm = ScanPixels.diameter(input.getText().toString());
                if (mm == null) error = R.string.screw_error_empty;
                else screwMm = mm;
            } catch (IllegalArgumentException e) {
                error = R.string.screw_error_invalid;
            }
            if (error != null) {
                helper.setText(error);
                helper.setTextColor(activity.getColor(R.color.error));
                field.setBackgroundResource(R.drawable.bg_field_error);
                return;
            }
            updateChip();
            dialog.dismiss();
        };
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                helper.setText(R.string.screw_helper);
                helper.setTextColor(activity.getColor(R.color.on_surface_variant));
                field.setBackgroundResource(R.drawable.bg_field);
            }
        });
        input.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            apply.run();
            return true;
        });
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> apply.run()));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
        input.requestFocus();
    }

    private void updateChip() {
        String value = format(screwMm);
        SpannableString text = new SpannableString(activity.getString(R.string.screw_chip, value));
        text.setSpan(new ForegroundColorSpan(activity.getColor(R.color.accent_yellow)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new StyleSpan(Typeface.BOLD), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        chip.setText(text);
        chip.setContentDescription(activity.getString(R.string.screw_chip_description, value));
    }

    private String screwLabel() {
        return activity.getString(R.string.drawing_screw, format(screwMm)).toUpperCase(Locale.GERMANY);
    }

    private String str(int id) {
        return activity.getString(id);
    }

    private static String format(double mm) {
        NumberFormat format = NumberFormat.getNumberInstance(Locale.GERMANY);
        format.setMaximumFractionDigits(2);
        return format.format(mm);
    }

    static String tenths(long tenths) {
        return String.format(Locale.GERMANY, "%.1f", tenths / 10.0);
    }
}
