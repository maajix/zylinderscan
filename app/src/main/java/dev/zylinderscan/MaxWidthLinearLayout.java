package dev.zylinderscan;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.LinearLayout;

/** LinearLayout capped at content_max_width so the sheet stays readable on tablets and foldables. */
public final class MaxWidthLinearLayout extends LinearLayout {
    private final int maxWidth;

    // Public so LayoutInflater can construct it from XML.
    public MaxWidthLinearLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        maxWidth = getResources().getDimensionPixelSize(R.dimen.content_max_width);
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        if (width > maxWidth) {
            int mode = MeasureSpec.getMode(widthMeasureSpec);
            widthMeasureSpec = MeasureSpec.makeMeasureSpec(maxWidth,
                    mode == MeasureSpec.UNSPECIFIED ? MeasureSpec.AT_MOST : mode);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }
}
