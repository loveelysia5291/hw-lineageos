/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 1:1 Huawei EMUI 10 Color Mode & 2D Color Temperature Wheel Settings UI
 * matching Settings.apk res/layout/color_settings.xml & HwColorSettingsFragment.
 */
public final class DisplayColorModeActivity extends Activity {

    private boolean mDark;
    private int mBgPage;
    private int mBgSectionGap;
    private int mHairlineColor;
    private int mTextPrimary;
    private int mTextSecondary;

    private EmuiRadioView mRadioStandard;
    private EmuiRadioView mRadioVivid;
    private EmuiRadioView mRadioDefault;
    private EmuiRadioView mRadioWarm;
    private EmuiRadioView mRadioCool;
    private ColorWheelView mColorWheel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        initPalette();
        Window win = getWindow();
        if (win != null) {
            win.setStatusBarColor(mBgPage);
            win.setNavigationBarColor(mBgPage);
        }

        setContentView(buildRootLayout());

        if (win != null) {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController ic = win.getInsetsController();
                if (ic != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ic.setSystemBarsAppearance(mDark ? 0 : mask, mask);
                }
            } else {
                int vis = win.getDecorView().getSystemUiVisibility();
                if (!mDark) {
                    vis |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    vis &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                win.getDecorView().setSystemUiVisibility(vis);
            }
        }

        DisplayColorController.applyAll(this);
        DolbySyncService.start(this);
        refreshUi();
    }

    private void initPalette() {
        int uiMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        mDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);
        mBgPage = mDark ? 0xFF000000 : 0xFFFFFFFF;
        mBgSectionGap = mDark ? 0xFF17171A : 0xFFF2F3F5;
        mHairlineColor = mDark ? 0x1FFFFFFF : 0x14000000;
        mTextPrimary = mDark ? 0xFFF0F0F0 : 0xFF191919;
        mTextSecondary = mDark ? 0xFF999999 : 0xFF666666;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    @SuppressWarnings("deprecation")
    private View buildRootLayout() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(mBgPage);
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            int left;
            int right;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                top = bars.top;
                bottom = bars.bottom;
                left = bars.left;
                right = bars.right;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
            }
            v.setPadding(left, top, right, bottom);
            return insets;
        });

        /* EMUI 10 Header Bar: ←  色彩調節與色溫 */
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), 0, dp(16), 0);

        BackArrowView backBtn = new BackArrowView(this, mTextPrimary);
        applyRipple(backBtn, true);
        backBtn.setContentDescription("返回");
        backBtn.setOnClickListener(v -> finish());
        header.addView(backBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));

        TextView headerTitle = new TextView(this);
        headerTitle.setText("色彩調節與色溫");
        headerTitle.setTextColor(mTextPrimary);
        headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        headerTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        titleLp.setMarginStart(dp(10));
        header.addView(headerTitle, titleLp);

        page.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;

        LinearLayout modeCol = buildColorModeSection(landscape);
        LinearLayout tempCol = buildColorTempSection(landscape);

        if (landscape) {
            LinearLayout cols = new LinearLayout(this);
            cols.setOrientation(LinearLayout.HORIZONTAL);
            cols.addView(modeCol, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

            View vSplit = new View(this);
            vSplit.setBackgroundColor(mHairlineColor);
            LinearLayout.LayoutParams vsLp = new LinearLayout.LayoutParams(
                    Math.max(1, dp(0.75f)), ViewGroup.LayoutParams.MATCH_PARENT);
            vsLp.topMargin = dp(12);
            vsLp.bottomMargin = dp(12);
            cols.addView(vSplit, vsLp);

            cols.addView(tempCol, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
            root.addView(cols, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            root.addView(modeCol, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(makeSectionGap());
            root.addView(tempCol, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        return page;
    }

    private LinearLayout buildColorModeSection(boolean landscape) {
        LinearLayout sec = new LinearLayout(this);
        sec.setOrientation(LinearLayout.VERTICAL);

        /* Sample Photo (Settings.apk image_coloradgust_sample.png, 984x554) */
        ImageView sampleImg = new ImageView(this);
        sampleImg.setImageResource(R.drawable.image_coloradgust_sample);
        sampleImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        sampleImg.setAdjustViewBounds(true);
        LinearLayout.LayoutParams imgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        imgLp.leftMargin = dp(24);
        imgLp.rightMargin = dp(24);
        imgLp.topMargin = dp(8);
        sampleImg.setMaxHeight(dp(landscape ? 240 : 250));
        sec.addView(sampleImg, imgLp);

        mRadioStandard = new EmuiRadioView(this, mDark);
        mRadioVivid = new EmuiRadioView(this, mDark);

        LinearLayout modeGroup = new LinearLayout(this);
        modeGroup.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mgLp.topMargin = dp(12);
        modeGroup.addView(buildModeRow(
                "標準",
                mRadioStandard,
                DisplayColorController.MODE_STANDARD_SRGB,
                true));
        modeGroup.addView(buildModeRow(
                "鮮豔",
                mRadioVivid,
                DisplayColorController.MODE_VIVID,
                false));
        sec.addView(modeGroup, mgLp);
        return sec;
    }

    private LinearLayout buildColorTempSection(boolean landscape) {
        LinearLayout sec = new LinearLayout(this);
        sec.setOrientation(LinearLayout.VERTICAL);

        TextView tempTitle = new TextView(this);
        tempTitle.setText("色溫");
        tempTitle.setTextColor(mTextPrimary);
        tempTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tempTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tempTitle.setPadding(dp(24), dp(landscape ? 8 : 16), dp(24), dp(4));
        sec.addView(tempTitle);

        TextView tempDesc = new TextView(this);
        tempDesc.setText("在色環上輕觸或拖曳圓點，可更改色溫。選取「預設」以還原初始狀態。");
        tempDesc.setTextColor(mTextSecondary);
        tempDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tempDesc.setLineSpacing(dp(2), 1.0f);
        tempDesc.setPadding(dp(24), 0, dp(24), dp(14));
        sec.addView(tempDesc);

        int wheelDp = 220;
        mColorWheel = new ColorWheelView(this);
        LinearLayout.LayoutParams wheelLp = new LinearLayout.LayoutParams(dp(wheelDp), dp(wheelDp));
        wheelLp.gravity = Gravity.CENTER_HORIZONTAL;
        wheelLp.bottomMargin = dp(14);
        mColorWheel.setListener(new WheelChangeListener(this));
        sec.addView(mColorWheel, wheelLp);

        mRadioDefault = new EmuiRadioView(this, mDark);
        mRadioWarm = new EmuiRadioView(this, mDark);
        mRadioCool = new EmuiRadioView(this, mDark);

        sec.addView(buildTempPresetRow("預設", mRadioDefault,
                DisplayColorController.TEMP_DEFAULT, true));
        sec.addView(buildTempPresetRow("暖色", mRadioWarm,
                DisplayColorController.TEMP_WARM, true));
        sec.addView(buildTempPresetRow("冷色", mRadioCool,
                DisplayColorController.TEMP_COOL, false));
        return sec;
    }

    private View makeSectionGap() {
        View gap = new View(this);
        gap.setBackgroundColor(mBgSectionGap);
        gap.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));
        return gap;
    }

    private View makeHairlineDivider() {
        View line = new View(this);
        line.setBackgroundColor(mHairlineColor);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.75f)));
        lp.setMarginStart(dp(24));
        lp.setMarginEnd(dp(24));
        line.setLayoutParams(lp);
        return line;
    }

    private View buildModeRow(String titleText, EmuiRadioView radio,
                              int modeVal, boolean showDivider) {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(15), dp(24), dp(15));
        applyRipple(row, false);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(mTextPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        tLp.setMarginEnd(dp(16));

        row.addView(title, tLp);
        row.addView(radio, new LinearLayout.LayoutParams(dp(22), dp(22)));
        row.setOnClickListener(v -> {
            DisplayColorController.setColorMode(this, modeVal);
            refreshUi();
        });

        wrapper.addView(row);
        if (showDivider) {
            wrapper.addView(makeHairlineDivider());
        }
        return wrapper;
    }

    private View buildTempPresetRow(String titleText, EmuiRadioView radio,
                                    int presetVal, boolean showDivider) {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(15), dp(24), dp(15));
        applyRipple(row, false);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(mTextPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        tLp.setMarginEnd(dp(16));

        row.addView(title, tLp);
        row.addView(radio, new LinearLayout.LayoutParams(dp(22), dp(22)));
        row.setOnClickListener(v -> {
            DisplayColorController.setTempPreset(this, presetVal);
            refreshUi();
        });

        wrapper.addView(row);
        if (showDivider) {
            wrapper.addView(makeHairlineDivider());
        }
        return wrapper;
    }

    private void applyRipple(View v, boolean borderless) {
        int attr = borderless && Build.VERSION.SDK_INT >= 21
                ? android.R.attr.selectableItemBackgroundBorderless
                : android.R.attr.selectableItemBackground;
        TypedArray ta = obtainStyledAttributes(new int[]{attr});
        Drawable d = ta.getDrawable(0);
        ta.recycle();
        if (d != null) {
            v.setBackground(d);
        }
    }

    private void updatePresetRadiosOnly() {
        int preset = DisplayColorController.getTempPreset(this);
        mRadioDefault.setChecked(preset == DisplayColorController.TEMP_DEFAULT);
        mRadioWarm.setChecked(preset == DisplayColorController.TEMP_WARM);
        mRadioCool.setChecked(preset == DisplayColorController.TEMP_COOL);
    }

    private void refreshUi() {
        int mode = DisplayColorController.getColorMode(this);
        mRadioStandard.setChecked(mode == DisplayColorController.MODE_STANDARD_SRGB);
        mRadioVivid.setChecked(mode == DisplayColorController.MODE_VIVID);

        updatePresetRadiosOnly();

        if (mColorWheel != null) {
            mColorWheel.setPoint(
                    DisplayColorController.getWheelX(this),
                    DisplayColorController.getWheelY(this));
        }
    }

    private static final class WheelChangeListener implements ColorWheelView.OnWheelChangeListener {
        private final DisplayColorModeActivity mOwner;

        WheelChangeListener(DisplayColorModeActivity owner) {
            mOwner = owner;
        }

        @Override
        public void onWheelChanged(float x660, float y660) {
            DisplayColorController.setCustomWheelPos(mOwner, x660, y660);
            mOwner.updatePresetRadiosOnly();
        }
    }

    private static final class BackArrowView extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        BackArrowView(Context ctx, int color) {
            super(ctx);
            mPaint.setColor(color);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
            mPaint.setStrokeJoin(Paint.Join.ROUND);
            mPaint.setStrokeWidth(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 1.9f, ctx.getResources().getDisplayMetrics()));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float len = Math.min(w, h) * 0.22f;
            canvas.drawLine(cx - len, cy, cx + len, cy, mPaint);
            canvas.drawLine(cx - len, cy, cx - len * 0.15f, cy - len * 0.85f, mPaint);
            canvas.drawLine(cx - len, cy, cx - len * 0.15f, cy + len * 0.85f, mPaint);
        }
    }

    private static final class ColorWheelView extends View {
        interface OnWheelChangeListener {
            void onWheelChanged(float x660, float y660);
        }

        private final Bitmap mWheelBmp;
        private final Bitmap mKnobBmp;
        private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect mSrcWheel = new Rect();
        private final RectF mDstWheel = new RectF();
        private final Rect mSrcKnob = new Rect();
        private final RectF mDstKnob = new RectF();

        private float mX660 = DisplayColorController.DEFAULT_X;
        private float mY660 = DisplayColorController.DEFAULT_Y;
        private boolean mDragging = false;
        private OnWheelChangeListener mListener;

        ColorWheelView(Context ctx) {
            super(ctx);
            mWheelBmp = BitmapFactory.decodeResource(ctx.getResources(), R.drawable.color_circle);
            mKnobBmp = BitmapFactory.decodeResource(ctx.getResources(), R.drawable.ic_wb_control_point);
            if (mWheelBmp != null) {
                mSrcWheel.set(0, 0, mWheelBmp.getWidth(), mWheelBmp.getHeight());
            }
            if (mKnobBmp != null) {
                mSrcKnob.set(0, 0, mKnobBmp.getWidth(), mKnobBmp.getHeight());
            }
        }

        void setListener(OnWheelChangeListener listener) {
            mListener = listener;
        }

        void setPoint(float x660, float y660) {
            float[] clamped = DisplayColorController.clampToWheel(x660, y660);
            mX660 = clamped[0];
            mY660 = clamped[1];
            invalidate();
        }

        private void handleTouch(float vx, float vy) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) {
                return;
            }
            float knobR = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 11f, getResources().getDisplayMetrics());
            float pad = knobR * 0.55f;
            float side = Math.min(w, h) - pad * 2f;
            if (side <= 0f) {
                return;
            }
            float left = (w - side) * 0.5f;
            float top = (h - side) * 0.5f;
            float rawX = ((vx - left) / side) * DisplayColorController.WHEEL_SIZE;
            float rawY = ((vy - top) / side) * DisplayColorController.WHEEL_SIZE;
            float[] clamped = DisplayColorController.clampToWheel(rawX, rawY);
            mX660 = clamped[0];
            mY660 = clamped[1];
            invalidate();
            if (mListener != null) {
                mListener.onWheelChanged(mX660, mY660);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                mDragging = true;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                handleTouch(ev.getX(), ev.getY());
                return true;
            } else if (action == MotionEvent.ACTION_MOVE && mDragging) {
                handleTouch(ev.getX(), ev.getY());
                return true;
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
                    && mDragging) {
                mDragging = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                handleTouch(ev.getX(), ev.getY());
                return true;
            }
            return super.onTouchEvent(ev);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) {
                return;
            }
            float knobR = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 11f, getResources().getDisplayMetrics());
            float pad = knobR * 0.55f;
            float side = Math.min(w, h) - pad * 2f;
            float left = (w - side) * 0.5f;
            float top = (h - side) * 0.5f;

            if (mWheelBmp != null) {
                mDstWheel.set(left, top, left + side, top + side);
                canvas.drawBitmap(mWheelBmp, mSrcWheel, mDstWheel, mBitmapPaint);
            }

            float kx = left + (mX660 / DisplayColorController.WHEEL_SIZE) * side;
            float ky = top + (mY660 / DisplayColorController.WHEEL_SIZE) * side;
            float r = mDragging ? knobR * 1.12f : knobR;
            if (mKnobBmp != null) {
                mDstKnob.set(kx - r, ky - r, kx + r, ky + r);
                canvas.drawBitmap(mKnobBmp, mSrcKnob, mDstKnob, mBitmapPaint);
            }
        }
    }

    private static final class EmuiRadioView extends View {
        private final boolean mDark;
        private boolean mChecked;
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float mStrokePx;

        EmuiRadioView(Context ctx, boolean dark) {
            super(ctx);
            mDark = dark;
            mStrokePx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 1.3f, ctx.getResources().getDisplayMetrics());
            mStrokePaint.setStyle(Paint.Style.STROKE);
            mStrokePaint.setStrokeWidth(mStrokePx);
            mFillPaint.setStyle(Paint.Style.FILL);
        }

        void setChecked(boolean checked) {
            mChecked = checked;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float outerR = Math.min(cx, cy) - mStrokePx;
            if (mChecked) {
                mFillPaint.setColor(0xFF007DFF);
                canvas.drawCircle(cx, cy, outerR, mFillPaint);
                mFillPaint.setColor(mDark ? 0xFF000000 : Color.WHITE);
                canvas.drawCircle(cx, cy, outerR * 0.42f, mFillPaint);
            } else {
                mStrokePaint.setColor(mDark ? 0xFF555558 : 0xFFC6C6C6);
                canvas.drawCircle(cx, cy, outerR, mStrokePaint);
            }
        }
    }
}
