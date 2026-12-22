package dev.zylinderscan;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.method.DigitsKeyListener;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.animation.ValueAnimator;
import android.view.DisplayCutout;
import android.view.HapticFeedbackConstants;
import android.view.animation.PathInterpolator;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Renders the camera, analysis and result states of activity_scan.xml (mockup m11); holds no ARCore state. */
final class ScanScreen {
    interface Listener {
        void onStartScan(double screwMm);
        void onStopScan();
        void onCancelAnalysis();
        void onNewScan();
        void onShare(Uri uri);

        /** The camera picture was tapped before a recording; x, y: 0..1 of the screen. */
        void onAimTap(float x, float y);
    }

    /**
     * The scan guide's hint for the pill, with the distance (cm), for CENTER the side of the lock, and for
     * LOWER/HIGHER the height to go (cm, 0 = no amount).
     */
    record Guide(ScanGuide.Hint hint, int distanceCm, ScanGuide.Side side, int heightCm) {
        static final Guide TAP = new Guide(ScanGuide.Hint.TAP, 0, ScanGuide.Side.LEFT, 0);
        static final Guide SEARCH = new Guide(ScanGuide.Hint.SEARCH, 0, ScanGuide.Side.LEFT, 0);
    }

    /** Swing state for the UI, built on the GL thread from SweepTracker and the frame count. */
    /**
     * progress: both sides together 0..1; left, right: each side 0..1; position: camera on the arc (0 left target,
     * 0.5 front, 1 right target); next: side to swing to, -1 left, +1 right, 0 none.
     */
    record Sweep(float progress, float left, float right, float position, int next, int frames, boolean tooFast,
            boolean needMoreFrames) {}

    /** Frames for an analysis: one per 2 degrees of yaw, both sides to 50 degrees give up to 50. */
    static final int MIN_FRAMES = 30;

    private enum Mode { PREPARING, READY, STARTING, RECORDING, ANALYSING, RESULT, HISTORY }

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
    private final View pillSteps;
    private final AimView aim;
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
    private final TextView controlWide;
    // Large font scales: "Kontrollbild" sits below the button row when it does not fit next to "Neu scannen".
    private boolean controlShown;
    private boolean controlStacked;
    private Runnable tableFit;
    /** Target distance of the scan guide in cm, shown in the pill. */
    private static final int TARGET_CM = (int) Math.round(ScanGuide.TARGET_DISTANCE_M * 100);
    private final View viewer;
    private final ImageView viewerImage;
    private final TextView viewerSaved;

    // Volatile: the renderer reads mode and anchored to keep depth only on the aim screen.
    private volatile Mode mode = Mode.PREPARING;
    private boolean tracking;
    private String notice;
    private String lastPill;
    private CharSequence pillFull;
    private CharSequence pillShort;
    private boolean pillShortShown;
    // Last dot colour, step and recording flag of the pill, and last frame count: redraw only on change.
    private long pillStyle = -1;
    // Pill look: the classic dot with steps, or a guide hint (glass, yellow, green) with an icon.
    private static final int LOOK_CLASSIC = 0, LOOK_GLASS = 1, LOOK_YELLOW = 2, LOOK_GREEN = 3;
    private int pillLook = LOOK_CLASSIC;
    private int pillIcon;
    private volatile boolean anchored;
    private boolean searching;
    private Guide lastGuide = Guide.TAP;
    // Shutter during the recording: an early tap warns first (StopGuard); the last swing state says how far.
    private final StopGuard stopGuard = new StopGuard();
    private Sweep lastSweep;
    private int lastFrames = -1;
    private int lastGuidePercent = -1;
    private double screwMm = 9.2;

    /** Ready for a recording: the lock was just set by a tap on the camera screen. */
    boolean recording() {
        return mode == Mode.RECORDING;
    }

    boolean canAutoStart() {
        return mode == Mode.READY;
    }

    /** The entered screw head diameter (mm). */
    double screwMm() {
        return screwMm;
    }
    private boolean innerLeft = true;
    private double leftMm;
    private double rightMm;
    private final HistoryScreen history;
    private final View historyButton;
    /** Held sideways: dimmed camera with a card that asks to turn the phone upright (setSideways). */
    private final View upright;
    private final View uprightCard;
    private final View uprightPhone;
    private final View uprightArrows;
    private static final long SIDEWAYS_SHOW_MS = 250;
    private static final long SIDEWAYS_HIDE_MS = 150;
    private static final long UPRIGHT_SPIN_MS = 2400;
    private boolean sidewaysNow;
    private boolean uprightShown;
    private boolean uprightShowPending;
    private boolean uprightHidePending;
    private int uprightTurn = 90;
    private ValueAnimator uprightSpin;
    private final Runnable showUpright = () -> {
        uprightShowPending = false;
        revealUpright();
    };
    private final Runnable hideUpright = () -> {
        uprightHidePending = false;
        if (!sidewaysNow) concealUpright(true);
    };
    private ScanHistory.Entry entry;
    private boolean fromHistory;

    ScanScreen(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        density = activity.getResources().getDisplayMetrics().density;
        scrimTop = find(R.id.scrim_top);
        scrimBottom = find(R.id.scrim_bottom);
        dim = find(R.id.dim);
        backdrop = find(R.id.backdrop);
        pill = find(R.id.pill);
        upright = find(R.id.upright);
        uprightCard = find(R.id.upright_card);
        uprightPhone = find(R.id.upright_phone);
        uprightArrows = find(R.id.upright_arrows);
        pillDot = find(R.id.pill_dot);
        pillText = find(R.id.pill_text);
        stepDots = new View[]{find(R.id.pill_step1), find(R.id.pill_step2), find(R.id.pill_step3)};
        pillSteps = find(R.id.pill_steps);
        aim = find(R.id.aim);
        aim.setTapListener(listener::onAimTap);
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
        controlWide = find(R.id.control_wide);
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
        history = new HistoryScreen(activity, new HistoryScreen.Listener() {
            @Override public void onOpenEntry(ScanHistory.Entry e, Bitmap overlay) {
                showEntry(e, overlay, true);
            }

            @Override public void onCloseHistory() {
                showIdle(null);
            }
        });
        historyButton = find(R.id.history_button);
        historyButton.setOnClickListener(view -> showHistory());
        swap.setOnClickListener(view -> {
            innerLeft = !innerLeft;
            renderMeasured();
            // The assignment is part of the saved scan.
            if (entry != null) {
                entry = entry.withInnerLeft(innerLeft);
                if (entry.id() != null) history.update(entry);
            }
        });
        find(R.id.new_scan).setOnClickListener(view -> listener.onNewScan());
        find(R.id.sheet_delete).setOnClickListener(view -> deleteShownEntry());
        find(R.id.share).setOnClickListener(view -> listener.onShare(
                entry == null || entry.id() == null || history.store() == null ? null : history.store().shareUri(entry)));
        control.setOnClickListener(view -> openControlImage());
        controlWide.setOnClickListener(view -> openControlImage());
        control.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> control.post(this::fitControl));
        find(R.id.viewer_close).setOnClickListener(view -> closeControlImage());

        // Re-check after every layout: the pill's free width is only known once it is laid out.
        pill.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> pill.post(this::fitPill));
        keepTitleWhole(find(R.id.sheet_header), find(R.id.sheet_title));
        fitTable(find(R.id.table));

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
        // Landscape: the top view moves to the lower left corner, so the ring in the middle stays free.
        boolean landscape = res.getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        FrameLayout.LayoutParams guideParams = (FrameLayout.LayoutParams) guide.getLayoutParams();
        guideParams.gravity = Gravity.BOTTOM | (landscape ? Gravity.START : Gravity.CENTER_HORIZONTAL);
        margins(guide, landscape ? left + dp(12) : 0, 0, 0, guideBottom);
        margins(message, left + dp(24), 0, right + dp(24), guideBottom + res.getDimensionPixelSize(R.dimen.guide_height) + dp(12));
        margins(cancel, 0, 0, 0, controlsBottom + dp(8));
        margins(analysis, left + dp(24), top + res.getDimensionPixelSize(R.dimen.sheet_top_gap), right + dp(24), controlsBottom + dp(72));
        margins(sheet, left + dp(10), top + res.getDimensionPixelSize(R.dimen.sheet_top_gap), right + dp(10), bottom + dp(10));
        margins(find(R.id.history), left + dp(10), top + dp(10), right + dp(10), bottom + dp(10));
        margins(find(R.id.undo), left + dp(16), 0, right + dp(16), bottom + dp(28));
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
        if (!tracking) {
            setPill(R.color.dot_searching, str(R.string.pill_searching), str(R.string.pill_searching_hint), -1, false);
        } else {
            setGuidePill(anchored ? lastGuide : searching ? Guide.SEARCH : Guide.TAP, false, 0);
        }
        aim.setTapEnabled(tracking);
        if (!tracking) aim.show(null);
        else if (!anchored) aim.show(AimView.State.TAP);
        if (text == null) text = notice != null ? notice : tracking ? null : str(R.string.guide_prepare);
        showMessage(text);
        guide.showReady();
        guide.setContentDescription(str(R.string.guide_description_ready));
        lastGuidePercent = -1;
        shutter.showStart();
        // Start only once the lock is set: the guide needs it.
        shutter.setEnabled(tracking && anchored);
        shutter.setContentDescription(str(R.string.action_start));
        chip.setEnabled(true);
        help.setVisibility(View.VISIBLE);
        historyButton.setVisibility(View.VISIBLE);
        counter.setVisibility(View.GONE);
    }

    void showStarting() {
        mode = Mode.STARTING;
        aim.setTapEnabled(false);
        showMessage(null);
        setPill(R.color.dot_recording, str(R.string.pill_starting), null, 0, true);
        shutter.setEnabled(false);
        chip.setEnabled(false);
    }

    /** Called about 15 times per second while recording. */
    void showRecording(Sweep s, Guide g) {
        if (mode != Mode.RECORDING) {
            // A tap at the start of the sweep sets the screw anew and restarts (ScanActivity.onAimTap).
            aim.setTapEnabled(true);
            mode = Mode.RECORDING;
            showLayer(Mode.RECORDING);
            showMessage(null);
            help.setVisibility(View.GONE);
            historyButton.setVisibility(View.GONE);
            counter.setVisibility(View.VISIBLE);
            lastFrames = -1;
            chip.setEnabled(false);
            shutter.setEnabled(true);
            shutter.setContentDescription(str(R.string.action_stop));
            stopGuard.reset();
        }
        lastSweep = s;
        // Exactly one hint: the guide decides, including the swing hints (side to go, too fast, more frames); after
        // an early shutter tap the stop warning replaces it for 3 s.
        if (stopGuard.warning(SystemClock.uptimeMillis())) showStopWarning(s);
        else setGuidePill(g, true, Math.max(0, MIN_FRAMES - s.frames()));
        guide.showSweep(s.left(), s.right(), s.position(), s.next());
        shutter.showRecording(s.progress());
        int percent = Math.round(s.progress() * 10) * 10;
        if (percent != lastGuidePercent) {
            lastGuidePercent = percent;
            guide.setContentDescription(activity.getString(R.string.guide_description, percent));
        }
        if (s.frames() == lastFrames) return;
        lastFrames = s.frames();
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

    void showAnalysing(int frames) {
        mode = Mode.ANALYSING;
        showLayer(Mode.ANALYSING);
        setPill(R.color.dot_analysing, str(R.string.pill_analysing), activity.getString(R.string.pill_frames, frames), 3, false);
        analysisDrawing.showPending(screwLabel(screwMm));
    }

    /**
     * A scan, just finished or opened from the history (then Back returns to the list). Without an id it could not be
     * saved: its values are shown with that note, and there is nothing to share or delete.
     */
    void showEntry(ScanHistory.Entry e, Bitmap overlay, boolean openedFromHistory) {
        mode = Mode.RESULT;
        fromHistory = openedFromHistory;
        entry = e;
        showLayer(Mode.RESULT);
        boolean valid = e.measured();
        boolean complete = e.complete();
        // Values with doubts (a side not sure, a partial sweep) are shown, marked uncertain.
        boolean uncertain = valid && (e.failure() != null || !complete);
        int seconds = (int) Math.round(e.durationMs() / 1000.0);
        String framesTime = activity.getString(R.string.pill_frames_time, e.frames(), seconds);
        if (valid && uncertain) setPill(R.color.dot_searching, str(R.string.pill_uncertain), framesTime, 3, false);
        else if (valid) setPill(R.color.dot_ready, str(R.string.pill_done), framesTime, 3, false);
        else if (!complete) setPill(R.color.dot_searching, str(R.string.pill_stopped), framesTime, 3, false);
        else setPill(R.color.dot_searching, str(R.string.pill_failed), framesTime, 3, false);

        int stampColor = activity.getColor(valid && !uncertain ? R.color.ink_blue : R.color.ink_error);
        stamp.setText(uncertain ? R.string.stamp_uncertain : valid ? R.string.stamp_measured
                : complete ? R.string.stamp_failed : R.string.stamp_partial);
        stamp.setTextColor(stampColor);
        ((GradientDrawable) stamp.getBackground().mutate()).setStroke(dp(1.5f), stampColor);

        if (valid) {
            if (uncertain) {
                String why = e.failure() == null ? "" : e.failure().trim();
                if (!complete && e.note() != null) why = (e.note() + " " + why).trim();
                sheetMessage.setText(activity.getString(R.string.result_uncertain, why));
                sheetMessage.setVisibility(View.VISIBLE);
            } else {
                sheetMessage.setVisibility(View.GONE);
            }
            leftMm = e.leftMm();
            rightMm = e.rightMm();
            innerLeft = e.innerLeft();
            renderMeasured();
        } else {
            String failure = e.failure() == null ? "" : e.failure().trim();
            String text;
            if (!complete) text = e.note() != null ? e.note() : str(R.string.result_stopped);
            else if (failure.isEmpty()) text = str(R.string.result_no_values);
            else text = activity.getString(R.string.result_failed, failure);
            sheetMessage.setText(text);
            sheetMessage.setVisibility(View.VISIBLE);
            drawing.showEmpty(screwLabel(e.screwMm()));
            drawing.setContentDescription(str(R.string.drawing_description_empty));
            tableTotal.setText("–");
        }
        boolean saved = e.id() != null;
        if (!saved) {
            String notSaved = str(R.string.result_not_saved);
            sheetMessage.setText(sheetMessage.getVisibility() == View.VISIBLE ? notSaved + " " + sheetMessage.getText() : notSaved);
            sheetMessage.setVisibility(View.VISIBLE);
        }
        find(R.id.share).setVisibility(saved ? View.VISIBLE : View.INVISIBLE);
        find(R.id.sheet_delete).setVisibility(saved ? View.VISIBLE : View.INVISIBLE);
        swap.setVisibility(valid ? View.VISIBLE : View.GONE);
        tableCapture.setText(framesTime);
        tableDate.setText(new SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY).format(new Date(e.createdAt())));
        viewerImage.setImageBitmap(overlay);
        viewerSaved.setText(saved ? activity.getString(R.string.saved, e.name()) : str(R.string.result_not_saved));
        showControl(overlay != null);
        // New values in cells of the same width: the table layout does not change, so fit again here.
        if (tableFit != null) sheetScroll.post(tableFit);
        sheetScroll.scrollTo(0, 0);
    }

    /** Trash on the result sheet: the scan goes as in the history (undo bar), then a new scan or back to the list. */
    private void deleteShownEntry() {
        ScanHistory.Entry e = entry;
        if (mode != Mode.RESULT || e == null) return;
        boolean backToList = fromHistory;
        history.deleteShown(e);
        if (backToList) {
            showHistory();
        } else {
            listener.onNewScan();
            // The undo bar sits at the bottom, over shutter and buttons: lift it above the camera controls.
            View bar = find(R.id.undo);
            bar.post(() -> liftAbove(bar, controls, guide));
        }
    }

    private void liftAbove(View bar, View... below) {
        if (bar.getVisibility() != View.VISIBLE) return;
        int[] at = new int[2];
        bar.getLocationInWindow(at);
        int left = at[0], right = at[0] + bar.getWidth(), bottom = at[1] + bar.getHeight();
        float lift = 0;
        for (View v : below) {
            if (v.getVisibility() != View.VISIBLE) continue;
            int[] o = new int[2];
            v.getLocationInWindow(o);
            boolean overlapsX = left < o[0] + v.getWidth() && o[0] < right;
            int limit = o[1] - dp(12);
            if (overlapsX && bottom - lift > limit) lift = bottom - limit;
        }
        bar.setTranslationY(-lift);
    }

    /**
     * Left and right stay in place; "Seiten tauschen" only moves the Innen/Außen badges. Values in millimetres with two
     * decimals (shownMm); a side that was not found shows a dash.
     */
    private void renderMeasured() {
        String left = shownMm(leftMm), right = shownMm(rightMm);
        drawing.showMeasured(left, right, innerLeft, screwLabel(entry == null ? screwMm : entry.screwMm()));
        String inner = str(R.string.badge_inner);
        String outer = str(R.string.badge_outer);
        drawing.setContentDescription(activity.getString(R.string.drawing_description,
                innerLeft ? inner : outer, left, innerLeft ? outer : inner, right));
        // The total adds the shown (two-decimal) values so the numbers add up.
        tableTotal.setText(Double.isFinite(leftMm) && Double.isFinite(rightMm)
                ? activity.getString(R.string.value_mm, shownMm((Math.round(leftMm * 100) + Math.round(rightMm * 100)) / 100.0)) : "–");
        if (tableFit != null) sheetScroll.post(tableFit);
    }

    /** "Kontrollbild" in the button row, or below it when it would break there; INVISIBLE keeps share on the right. */
    private void showControl(boolean shown) {
        controlShown = shown;
        control.setVisibility(shown && !controlStacked ? View.VISIBLE : View.INVISIBLE);
        controlWide.setVisibility(shown && controlStacked ? View.VISIBLE : View.GONE);
    }

    private void fitControl() {
        TextView button = (TextView) control;
        int available = button.getWidth() - button.getCompoundPaddingLeft() - button.getCompoundPaddingRight();
        if (available <= 0) return;
        boolean stacked = button.getPaint().measureText(button.getText().toString()) > available;
        if (stacked == controlStacked) return;
        controlStacked = stacked;
        showControl(controlShown);
    }

    /** Storage for the history; the demo mode passes an in-memory one. */
    void setHistoryStore(HistoryStore store) {
        history.setStore(store);
    }

    /** The app goes to the background: a deletion waiting for undo becomes final. */
    void onStop() {
        history.commitPending();
    }

    void showHistory() {
        if (mode != Mode.READY && mode != Mode.PREPARING && mode != Mode.RESULT) return;
        mode = Mode.HISTORY;
        showLayer(Mode.HISTORY);
    }

    /** The lock was set (or cleared for a new scan); the shutter needs it. */
    void setAnchored(boolean value) {
        anchored = value;
        searching = false;
        lastGuide = Guide.TAP;
        if (mode != Mode.READY) return;
        shutter.setEnabled(tracking && anchored);
        if (!anchored) {
            setGuidePill(Guide.TAP, false, 0);
            aim.show(AimView.State.TAP);
        }
    }

    /** Tapped, but no point on the lock measured yet: "Handy leicht bewegen" until the lock is set. */
    void setSearching(boolean value) {
        searching = value;
        if (mode == Mode.READY && !anchored) setGuidePill(value ? Guide.SEARCH : Guide.TAP, false, 0);
    }

    /** About 15 times per second before the recording, once the lock is set. */
    void showAim(Guide g) {
        if (mode != Mode.READY || !anchored) return;
        lastGuide = g;
        setGuidePill(g, false, 0);
    }

    /** Target ring and dot; any thread (the renderer calls it every frame). */
    AimView aim() {
        return aim;
    }

    /** Camera screen without a capture (no result, history or analysis on top). */
    boolean showsCamera() {
        return mode == Mode.PREPARING || mode == Mode.READY;
    }

    /** Camera screen waiting for the lock tap; any thread. */
    boolean aiming() {
        return showsCamera() && !anchored;
    }

    /** Demo hooks. */
    HistoryScreen historyScreen() {
        return history;
    }

    /** Shows the views of one stage: camera controls, analysis card, result sheet or history. */
    private void showLayer(Mode stage) {
        boolean camera = stage != Mode.ANALYSING && stage != Mode.RESULT && stage != Mode.HISTORY;
        pill.setVisibility(stage == Mode.HISTORY ? View.GONE : View.VISIBLE);
        if (stage == Mode.HISTORY) history.show();
        else if (history.isShown()) history.hide();
        if (stage != Mode.RESULT) entry = null;
        int cameraVisible = camera ? View.VISIBLE : View.GONE;
        guide.setVisibility(cameraVisible);
        controls.setVisibility(cameraVisible);
        aim.setVisibility(cameraVisible);
        if (!camera) aim.setTapEnabled(false);
        scrimTop.setVisibility(View.VISIBLE);
        scrimBottom.setVisibility(cameraVisible);
        dim.setVisibility(camera ? View.GONE : View.VISIBLE);
        analysis.setVisibility(stage == Mode.ANALYSING ? View.VISIBLE : View.GONE);
        cancel.setVisibility(stage == Mode.ANALYSING ? View.VISIBLE : View.GONE);
        sheet.setVisibility(stage == Mode.RESULT ? View.VISIBLE : View.GONE);
        if (!camera) showMessage(null);
        if (stage != Mode.RESULT) closeControlImage();
        syncUpright(camera);
    }

    /**
     * The phone is held sideways (ScanGuide.sideways): the recording takes no frames, so the camera dims and a card
     * asks to hold it upright. turn: the card's rotation so it reads in landscape (ScanGuide.readingTurn). Shown
     * after SIDEWAYS_SHOW_MS and hidden after SIDEWAYS_HIDE_MS, so a swing past 45 degrees does not flash it.
     */
    void setSideways(boolean sideways, int turn) {
        sidewaysNow = sideways;
        if (sideways && turn != uprightTurn) {
            uprightTurn = turn;
            if (uprightShown) orientUpright();
        }
        syncUpright(cameraStage());
    }

    private boolean cameraStage() {
        return mode == Mode.PREPARING || mode == Mode.READY || mode == Mode.STARTING || mode == Mode.RECORDING;
    }

    private void syncUpright(boolean camera) {
        if (sidewaysNow && camera) {
            if (uprightHidePending) {
                upright.removeCallbacks(hideUpright);
                uprightHidePending = false;
            }
            if (!uprightShown && !uprightShowPending) {
                uprightShowPending = true;
                upright.postDelayed(showUpright, SIDEWAYS_SHOW_MS);
            }
            return;
        }
        if (uprightShowPending) {
            upright.removeCallbacks(showUpright);
            uprightShowPending = false;
        }
        if (!uprightShown) return;
        if (!camera) {
            if (uprightHidePending) upright.removeCallbacks(hideUpright);
            uprightHidePending = false;
            concealUpright(false);
        } else if (!uprightHidePending) {
            uprightHidePending = true;
            upright.postDelayed(hideUpright, SIDEWAYS_HIDE_MS);
        }
    }

    private void revealUpright() {
        if (uprightShown || !sidewaysNow || !cameraStage()) return;
        uprightShown = true;
        orientUpright();
        upright.animate().cancel();
        upright.setAlpha(0f);
        upright.setVisibility(View.VISIBLE);
        upright.animate().alpha(1f).setDuration(180).start();
        uprightCard.setScaleX(0.94f);
        uprightCard.setScaleY(0.94f);
        uprightCard.animate().scaleX(1f).scaleY(1f).setDuration(220)
                .setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f)).start();
        // Frames are being skipped right now: a buzz in the hand, too.
        if (mode == Mode.RECORDING) upright.performHapticFeedback(Build.VERSION.SDK_INT >= 30
                ? HapticFeedbackConstants.REJECT : HapticFeedbackConstants.LONG_PRESS);
    }

    private void concealUpright(boolean animated) {
        if (!uprightShown) return;
        uprightShown = false;
        stopUprightSpin();
        upright.animate().cancel();
        uprightCard.animate().cancel();
        if (!animated) {
            upright.setVisibility(View.GONE);
            return;
        }
        upright.animate().alpha(0f).setDuration(150).withEndAction(() -> {
            if (!uprightShown) upright.setVisibility(View.GONE);
        }).start();
    }

    /** Card upright for someone holding the phone sideways; the phone icon turns the way the hand has to. */
    private void orientUpright() {
        uprightCard.setRotation(uprightTurn);
        uprightArrows.setScaleX(uprightTurn > 0 ? 1 : -1);
        stopUprightSpin();
        uprightPhone.setAlpha(1f);
        uprightPhone.setRotation(0);
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        // Starts as the phone is held (turned against the card), turns upright, rests, fades and starts over.
        float from = -uprightTurn;
        PathInterpolator ease = new PathInterpolator(0.2f, 0f, 0f, 1f);
        uprightSpin = ValueAnimator.ofFloat(0f, 1f);
        uprightSpin.setDuration(UPRIGHT_SPIN_MS);
        uprightSpin.setRepeatCount(ValueAnimator.INFINITE);
        uprightSpin.setInterpolator(null);
        uprightSpin.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            float turned = t < 0.2f ? 0 : t < 0.55f ? ease.getInterpolation((t - 0.2f) / 0.35f) : 1;
            uprightPhone.setRotation(from * (1 - turned));
            uprightPhone.setAlpha(t < 0.08f ? t / 0.08f : t > 0.9f ? (1 - t) / 0.1f : 1);
        });
        uprightSpin.start();
    }

    private void stopUprightSpin() {
        if (uprightSpin == null) return;
        uprightSpin.cancel();
        uprightSpin = null;
    }

    private void showMessage(String text) {
        message.setText(text);
        message.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    /** Dot colour, bold state and muted hint; currentStep -1 none, 0..2 current, 3 all done. */
    /** Guide hint in the pill: one icon, the hint in bold and an optional detail. */
    private void setGuidePill(Guide g, boolean recording, int framesMissing) {
        switch (g.hint()) {
            case TAP -> setHintPill(LOOK_GLASS, R.drawable.ic_hint_tap, str(R.string.hint_tap),
                    activity.getString(R.string.hint_tap_detail, TARGET_CM));
            case SEARCH -> setHintPill(LOOK_GLASS, R.drawable.ic_hint_move, str(R.string.hint_search),
                    str(R.string.hint_search_detail));
            case LOWER -> setHintPill(LOOK_YELLOW, R.drawable.ic_hint_down, g.heightCm() > 0
                    ? activity.getString(R.string.hint_lower_cm, g.heightCm()) : str(R.string.hint_lower), null);
            case HIGHER -> setHintPill(LOOK_YELLOW, R.drawable.ic_hint_up, g.heightCm() > 0
                    ? activity.getString(R.string.hint_higher_cm, g.heightCm()) : str(R.string.hint_higher), null);
            case CLOSER -> setHintPill(LOOK_YELLOW, R.drawable.ic_hint_closer, str(R.string.hint_closer),
                    activity.getString(R.string.hint_distance, g.distanceCm(), TARGET_CM));
            case FARTHER -> setHintPill(LOOK_YELLOW, R.drawable.ic_hint_farther, str(R.string.hint_farther),
                    activity.getString(R.string.hint_distance, g.distanceCm(), TARGET_CM));
            case UPRIGHT -> setHintPill(LOOK_YELLOW, R.drawable.ic_hint_move, str(R.string.hint_upright),
                    str(R.string.hint_upright_detail));
            case CENTER -> setHintPill(LOOK_YELLOW, switch (g.side()) {
                case LEFT -> R.drawable.ic_hint_left;
                case RIGHT -> R.drawable.ic_hint_right;
                case UP -> R.drawable.ic_hint_up;
                case DOWN -> R.drawable.ic_hint_down;
            }, str(R.string.hint_center), null);
            case TOO_FAST -> setHintPill(LOOK_YELLOW, R.drawable.ic_hint_slow, str(R.string.pill_too_fast), null);
            case GO_LEFT -> setHintPill(LOOK_GREEN, R.drawable.ic_hint_left, str(R.string.hint_go_left),
                    str(R.string.hint_go_left_detail));
            case GO_RIGHT -> setHintPill(LOOK_GREEN, R.drawable.ic_hint_right, str(R.string.hint_go_right),
                    str(R.string.hint_go_right_detail));
            case MORE_FRAMES -> setHintPill(LOOK_YELLOW, R.drawable.ic_hint_back, str(R.string.pill_more_frames),
                    activity.getString(R.string.pill_more_frames_hint, framesMissing));
            case OK -> setHintPill(LOOK_GREEN, R.drawable.ic_hint_ok, str(R.string.hint_ok),
                    str(recording ? R.string.hint_ok_recording : R.string.hint_ok_aiming));
        }
    }

    private void setHintPill(int look, int icon, String state, String hint) {
        int muted = look == LOOK_GLASS ? activity.getColor(R.color.on_glass_muted)
                : GuideView.withAlpha(activity.getColor(R.color.ink), 0.72f);
        setPillText(look, state, hint, muted);
        if (look == pillLook && icon == pillIcon) return;
        pillLook = look;
        pillIcon = icon;
        pillStyle = -1;
        if (look == LOOK_GLASS) {
            pill.setBackgroundResource(R.drawable.bg_glass);
        } else {
            GradientDrawable background = new GradientDrawable();
            background.setCornerRadius(dp(999));
            background.setColor(activity.getColor(look == LOOK_GREEN ? R.color.dot_ready : R.color.accent_yellow));
            pill.setBackground(background);
        }
        pillDot.setBackgroundResource(icon);
        resize(pillDot, dp(20));
        pillText.setTextColor(activity.getColor(look == LOOK_GLASS ? R.color.on_glass : R.color.ink));
        pillSteps.setVisibility(View.GONE);
    }

    private static void resize(View view, int size) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params.width == size && params.height == size) return;
        params.width = size;
        params.height = size;
        view.setLayoutParams(params);
    }

    private void setPill(int dotColor, String state, String hint, int currentStep, boolean recording) {
        if (pillLook != LOOK_CLASSIC) {
            pillLook = LOOK_CLASSIC;
            pillIcon = 0;
            pillStyle = -1;
            pill.setBackgroundResource(R.drawable.bg_glass);
            resize(pillDot, dp(14));
            pillText.setTextColor(activity.getColor(R.color.on_glass));
            pillSteps.setVisibility(View.VISIBLE);
        }
        setPillText(LOOK_CLASSIC, state, hint, activity.getColor(R.color.on_glass_muted));
        setPillStyle(dotColor, currentStep, recording);
    }

    /** Bold state and muted hint; the pill keeps the full text for TalkBack when it shows only the state. */
    private void setPillText(int look, String state, String hint, int mutedColor) {
        String plain = hint == null ? state : state + " · " + hint;
        String key = look + plain;
        if (!key.equals(lastPill)) {
            lastPill = key;
            SpannableString text = new SpannableString(plain);
            text.setSpan(new StyleSpan(Typeface.BOLD), 0, state.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (hint != null) {
                int start = state.length() + 1;
                text.setSpan(new ForegroundColorSpan(mutedColor), start, plain.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                text.setSpan(new TypefaceSpan("sans-serif"), start, plain.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            pillFull = text;
            if (hint == null) {
                pillShort = text;
            } else {
                SpannableString state1 = new SpannableString(state);
                state1.setSpan(new StyleSpan(Typeface.BOLD), 0, state.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                pillShort = state1;
            }
            pillText.setText(pillFull);
            pillShortShown = false;
            fitPill();
            pill.setContentDescription(plain);
        }
    }

    private void setPillStyle(int dotColor, int currentStep, boolean recording) {
        long style = ((long) dotColor << 8) | ((currentStep + 1L) << 1) | (recording ? 1 : 0);
        if (style == pillStyle) return;
        pillStyle = style;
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

    /** The pill stays one line: the muted hint is dropped when state and hint do not fit side by side. */
    private void fitPill() {
        View parent = (View) pill.getParent();
        if (pillFull == null || pill.getWidth() == 0 || parent.getWidth() == 0) return;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) pill.getLayoutParams();
        int chrome = pill.getWidth() - pillText.getWidth();
        int available = parent.getWidth() - params.leftMargin - params.rightMargin - chrome
                - pillText.getCompoundPaddingLeft() - pillText.getCompoundPaddingRight();
        // A flag, not text identity: TextView copies spanned text, and a needless setText would re-trigger layout.
        boolean tooWide = Layout.getDesiredWidth(pillFull, pillText.getPaint()) > available;
        if (tooWide == pillShortShown) return;
        pillShortShown = tooWide;
        pillText.setText(tooWide ? pillShort : pillFull);
    }

    /** Large font scales: the stamp moves below the title instead of breaking "Maßzeichnung" mid-word. */
    private static void keepTitleWhole(LinearLayout header, TextView title) {
        header.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            if (header.getOrientation() != LinearLayout.HORIZONTAL || title.getLayout() == null
                    || title.getLayout().getLineCount() <= 1) return;
            header.post(() -> {
                header.setOrientation(LinearLayout.VERTICAL);
                View stamp = header.getChildAt(1);
                LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) stamp.getLayoutParams();
                params.gravity = Gravity.START;
                params.setMarginStart(0);
                params.topMargin = Math.round(8 * header.getResources().getDisplayMetrics().density);
                stamp.setLayoutParams(params);
                LinearLayout.LayoutParams block = (LinearLayout.LayoutParams) header.getChildAt(0).getLayoutParams();
                block.width = ViewGroup.LayoutParams.MATCH_PARENT;
                block.weight = 0;
                header.getChildAt(0).setLayoutParams(block);
            });
        });
    }

    /**
     * Large font scales: the small caps labels of the table shrink together instead of breaking ("GESAM/T"); the
     * values wrap only between words, and a word that does not fit its cell ("65,6 mm", "16.12.2026") shrinks
     * all values together.
     */
    private void fitTable(ViewGroup table) {
        List<TextView> labels = new ArrayList<>();
        List<TextView> values = new ArrayList<>();
        for (int i = 0; i < table.getChildCount(); i++) {
            if (table.getChildAt(i) instanceof ViewGroup cell && cell.getChildAt(0) instanceof TextView label
                    && cell.getChildAt(1) instanceof TextView value) {
                labels.add(label);
                values.add(value);
            }
        }
        if (labels.isEmpty()) return;
        float labelBase = labels.get(0).getTextSize();
        float valueBase = values.get(0).getTextSize();
        Paint paint = new Paint();
        tableFit = () -> {
            fitTogether(labels, labelBase, paint, false);
            fitTogether(values, valueBase, paint, true);
        };
        table.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> table.post(tableFit));
    }

    /** One text size for all views: each text (byWord: each word, split at normal spaces) fits its cell's width. */
    private static void fitTogether(List<TextView> views, float base, Paint paint, boolean byWord) {
        float scale = 1;
        for (TextView view : views) {
            View cell = (View) view.getParent();
            int available = cell.getWidth() - cell.getPaddingLeft() - cell.getPaddingRight() - 1;
            if (available <= 0) return;
            CharSequence text = view.getTransformationMethod() == null ? view.getText()
                    : view.getTransformationMethod().getTransformation(view.getText(), view);
            paint.set(view.getPaint());
            paint.setTextSize(base);
            for (String part : byWord ? text.toString().split(" ") : new String[]{text.toString()}) {
                if (!part.isEmpty()) scale = Math.min(scale, available / paint.measureText(part));
            }
        }
        float size = base * scale;
        if (Math.abs(views.get(0).getTextSize() - size) < 0.5f) return;
        for (TextView view : views) view.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
    }

    private static GradientDrawable oval(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private void onShutter() {
        if (mode == Mode.READY && anchored) {
            listener.onStartScan(screwMm);
        } else if (mode == Mode.RECORDING) {
            Sweep s = lastSweep;
            StopGuard.Action action = s == null ? StopGuard.Action.STOP
                    : stopGuard.tap(SystemClock.uptimeMillis(), s.left(), s.right());
            if (action == StopGuard.Action.STOP) listener.onStopScan();
            else showStopWarning(s);
        }
    }

    /** First shutter tap before both sides are done: names the side to go; a second tap within 3 s stops. */
    private void showStopWarning(Sweep s) {
        boolean right = s.next() > 0;
        setHintPill(LOOK_YELLOW, right ? R.drawable.ic_hint_right : R.drawable.ic_hint_left, str(R.string.stop_warn),
                str(right ? R.string.stop_warn_right : R.string.stop_warn_left));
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
        if (viewer.getVisibility() == View.VISIBLE) {
            closeControlImage();
            return true;
        }
        if (mode == Mode.RESULT && fromHistory) {
            showHistory();
            return true;
        }
        if (mode == Mode.HISTORY || mode == Mode.RESULT) {
            showIdle(null);
            return true;
        }
        return false;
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

    private String screwLabel(double mm) {
        return activity.getString(R.string.drawing_screw, format(mm)).toUpperCase(Locale.GERMANY);
    }

    private String str(int id) {
        return activity.getString(id);
    }

    private static String format(double mm) {
        NumberFormat format = NumberFormat.getNumberInstance(Locale.GERMANY);
        format.setMaximumFractionDigits(2);
        return format.format(mm);
    }

    /** Millimetres with two decimals, German comma (34.694 -> "34,69", 38.2 -> "38,20"); a dash for no value. */
    static String shownMm(double mm) {
        return Double.isFinite(mm) ? String.format(Locale.GERMANY, "%.2f", mm) : "–";
    }

}
