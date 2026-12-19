/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 1:1 authentic Huawei EMUI 10 Dolby Atmos Settings UI for MediaPad M6 10.8 (SCM-W09).
 */
public final class DolbyAtmosActivity extends Activity {

    private boolean mDark;
    private boolean mRefreshing;
    private boolean mReceiverRegistered;

    private LinearLayout mMasterRow;
    private TextView mMasterTitle;
    private TextView mMasterSubtitle;
    private EmuiSwitchView mMasterSwitch;

    private LinearLayout mRowSmart;
    private LinearLayout mRowMovie;
    private LinearLayout mRowMusic;
    private TextView mTitleSmart;
    private TextView mTitleMovie;
    private TextView mTitleMusic;
    private TextView mSubSmart;
    private TextView mSubMovie;
    private TextView mSubMusic;
    private EmuiRadioView mRadioSmart;
    private EmuiRadioView mRadioMovie;
    private EmuiRadioView mRadioMusic;

    private static final class UiStateReceiver extends BroadcastReceiver {
        private final DolbyAtmosActivity mOwner;

        UiStateReceiver(DolbyAtmosActivity owner) {
            mOwner = owner;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            mOwner.refreshUi();
        }
    }

    private final BroadcastReceiver mStateReceiver = new UiStateReceiver(this);

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }

        try {
            startService(new Intent(this, DolbySyncService.class));
        } catch (Throwable ignored) {
        }

        mDark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;

        int bgPage = mDark ? Color.parseColor("#000000") : Color.parseColor("#FFFFFF");
        Window win = getWindow();
        if (win != null) {
            win.setStatusBarColor(bgPage);
            win.setNavigationBarColor(bgPage);
        }

        LinearLayout page = buildPageView();
        setContentView(page);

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
    }

    @SuppressWarnings("deprecation")
    LinearLayout buildPageView() {
        mDark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int bgPage = mDark ? Color.parseColor("#000000") : Color.parseColor("#FFFFFF");
        int bgDivider = mDark ? Color.parseColor("#17171A") : Color.parseColor("#F2F3F5");
        int textPrimary = mDark ? Color.parseColor("#F0F0F0") : Color.parseColor("#191919");
        int textSecondary = mDark ? Color.parseColor("#999999") : Color.parseColor("#666666");

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(bgPage);
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = 0;
            int bottom = 0;
            int left = 0;
            int right = 0;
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

        /* 1. EMUI 10 Header Bar: ←  杜比全景聲 */
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), 0, dp(14), 0);

        BackArrowView backBtn = new BackArrowView(this, textPrimary);
        applyRipple(backBtn, true);
        backBtn.setContentDescription("返回");
        backBtn.setOnClickListener(v -> finish());
        header.addView(backBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));

        TextView headerTitle = new TextView(this);
        headerTitle.setText("杜比全景聲");
        headerTitle.setTextColor(textPrimary);
        headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        headerTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        titleLp.setMarginStart(dp(10));
        header.addView(headerTitle, titleLp);

        page.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        /* Scrollable content area */
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        /* 2. Master Switch Row: [DD DOLBY ATMOS]  杜比全景聲 / 擴音器模式時無法關閉   [Switch] */
        mMasterRow = new LinearLayout(this);
        mMasterRow.setOrientation(LinearLayout.HORIZONTAL);
        mMasterRow.setGravity(Gravity.CENTER_VERTICAL);
        mMasterRow.setPadding(dp(24), dp(14), dp(24), dp(16));
        applyRipple(mMasterRow, false);

        DolbyLogoMarkView logoView = new DolbyLogoMarkView(this, textPrimary, bgPage);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(30), dp(36));
        logoLp.setMarginEnd(dp(18));
        mMasterRow.addView(logoView, logoLp);

        LinearLayout masterTextCol = new LinearLayout(this);
        masterTextCol.setOrientation(LinearLayout.VERTICAL);

        mMasterTitle = new TextView(this);
        mMasterTitle.setText("杜比全景聲");
        mMasterTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mMasterTitle.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        masterTextCol.addView(mMasterTitle);

        mMasterSubtitle = new TextView(this);
        mMasterSubtitle.setText("擴音器模式時無法關閉");
        mMasterSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        masterTextCol.addView(mMasterSubtitle, subLp);

        LinearLayout.LayoutParams textColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        textColLp.setMarginEnd(dp(16));
        mMasterRow.addView(masterTextCol, textColLp);

        mMasterSwitch = new EmuiSwitchView(this, mDark);
        mMasterRow.addView(mMasterSwitch, new LinearLayout.LayoutParams(dp(42), dp(22)));

        mMasterRow.setOnClickListener(v -> {
            if (mRefreshing || !DolbyController.isHeadphoneConnected(this)) {
                return;
            }
            boolean next = !DolbyController.isEnabled(this);
            DolbyController.setEnabled(this, next);
            refreshUi();
        });

        content.addView(mMasterRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 3. EMUI 10 Section Divider Strip */
        View sectionStrip = new View(this);
        sectionStrip.setBackgroundColor(bgDivider);
        content.addView(sectionStrip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(10)));

        /* 4. Section Title: 模式 */
        TextView modeHeader = new TextView(this);
        modeHeader.setText("模式");
        modeHeader.setTextColor(textSecondary);
        modeHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        modeHeader.setPadding(dp(24), dp(18), dp(24), dp(6));
        content.addView(modeHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 5. Three Authentic EMUI 10 Mode Rows: 智慧 / 電影院 / 音樂 */
        mTitleSmart = new TextView(this);
        mSubSmart = new TextView(this);
        mRadioSmart = new EmuiRadioView(this, mDark);
        mRowSmart = buildModeRow(
                "智慧",
                "識別內容並自動調節，以提供最佳音效",
                mTitleSmart, mSubSmart, mRadioSmart,
                DolbyController.PROFILE_SMART);
        content.addView(mRowSmart);

        mTitleMovie = new TextView(this);
        mSubMovie = new TextView(this);
        mRadioMovie = new EmuiRadioView(this, mDark);
        mRowMovie = buildModeRow(
                "電影院",
                "逼真的環繞立體聲和更清晰的對白，讓您體驗電影和電視節目的完整效果",
                mTitleMovie, mSubMovie, mRadioMovie,
                DolbyController.PROFILE_MOVIE);
        content.addView(mRowMovie);

        mTitleMusic = new TextView(this);
        mSubMusic = new TextView(this);
        mRadioMusic = new EmuiRadioView(this, mDark);
        mRowMusic = buildModeRow(
                "音樂",
                "音效飽滿細膩，在每個所傳遞的音符與節拍中賦予動人的力量",
                mTitleMusic, mSubMusic, mRadioMusic,
                DolbyController.PROFILE_MUSIC);
        content.addView(mRowMusic);

        scroll.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        return page;
    }

    private LinearLayout buildModeRow(String title, String summary,
                                      TextView titleTv, TextView subTv,
                                      EmuiRadioView radioView, int profileValue) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(14), dp(24), dp(14));
        applyRipple(row, false);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        titleTv.setText(title);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        col.addView(titleTv);

        subTv.setText(summary);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        subTv.setLineSpacing(dp(2), 1.0f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(3);
        col.addView(subTv, subLp);

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        colLp.setMarginEnd(dp(18));
        row.addView(col, colLp);

        row.addView(radioView, new LinearLayout.LayoutParams(dp(22), dp(22)));

        row.setOnClickListener(v -> {
            if (mRefreshing || !DolbyController.isEnabled(this)) {
                return;
            }
            DolbyController.setProfile(this, profileValue);
            refreshUi();
        });
        return row;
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

    @Override
    protected void onResume() {
        super.onResume();
        if (!mReceiverRegistered) {
            IntentFilter f = new IntentFilter(DolbyController.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mStateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mStateReceiver, f);
            }
            mReceiverRegistered = true;
        }
        DolbyController.applyAll(this);
        refreshUi();
    }

    @Override
    protected void onPause() {
        if (mReceiverRegistered) {
            try {
                unregisterReceiver(mStateReceiver);
            } catch (Throwable ignored) {
            }
            mReceiverRegistered = false;
        }
        super.onPause();
    }

    void refreshUi() {
        mRefreshing = true;
        try {
            boolean headphone = DolbyController.isHeadphoneConnected(this);
            boolean enabled = DolbyController.isEnabled(this);
            int profile = DolbyController.getProfile(this);

            int textPrimary = mDark ? Color.parseColor("#F0F0F0") : Color.parseColor("#191919");
            int textSecondary = mDark ? Color.parseColor("#999999") : Color.parseColor("#666666");
            int textMuted = mDark ? Color.parseColor("#6E6E73") : Color.parseColor("#999999");

            if (!headphone) {
                /* Speaker mode: locked ON, muted title + "擴音器模式時無法關閉", light-blue switch */
                mMasterTitle.setTextColor(textMuted);
                mMasterSubtitle.setTextColor(textMuted);
                mMasterSubtitle.setVisibility(View.VISIBLE);
                mMasterRow.setClickable(false);
                mMasterSwitch.setState(true, true);
            } else {
                /* Headphone mode: interactive switch */
                mMasterTitle.setTextColor(textPrimary);
                mMasterSubtitle.setVisibility(View.GONE);
                mMasterRow.setClickable(true);
                mMasterSwitch.setState(enabled, false);
            }

            int modeTitleColor = enabled ? textPrimary : textMuted;
            int modeSubColor = enabled ? textSecondary : textMuted;

            mTitleSmart.setTextColor(modeTitleColor);
            mTitleMovie.setTextColor(modeTitleColor);
            mTitleMusic.setTextColor(modeTitleColor);
            mSubSmart.setTextColor(modeSubColor);
            mSubMovie.setTextColor(modeSubColor);
            mSubMusic.setTextColor(modeSubColor);

            mRadioSmart.setChecked(profile == DolbyController.PROFILE_SMART, enabled);
            mRadioMovie.setChecked(profile == DolbyController.PROFILE_MOVIE, enabled);
            mRadioMusic.setChecked(profile == DolbyController.PROFILE_MUSIC, enabled);

            mRowSmart.setClickable(enabled);
            mRowMovie.setClickable(enabled);
            mRowMusic.setClickable(enabled);
        } finally {
            mRefreshing = false;
        }
    }

    private int dp(float val) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, val, getResources().getDisplayMetrics()));
    }

    /** Crisp EMUI left back arrow. */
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

    /** Authentic Dolby double-D rectangle mark + stacked DOLBY / ATMOS wordmark. */
    private static final class DolbyLogoMarkView extends View {
        private final Paint mFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mCutPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBoldTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRegTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mLeftD = new Path();
        private final Path mRightD = new Path();
        private final RectF mArcRect = new RectF();

        DolbyLogoMarkView(Context ctx, int fgColor, int bgColor) {
            super(ctx);
            mFgPaint.setColor(fgColor);
            mFgPaint.setStyle(Paint.Style.FILL);
            mCutPaint.setColor(bgColor);
            mCutPaint.setStyle(Paint.Style.FILL);

            mBoldTextPaint.setColor(fgColor);
            mBoldTextPaint.setTextAlign(Paint.Align.CENTER);
            mBoldTextPaint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));

            mRegTextPaint.setColor(fgColor);
            mRegTextPaint.setTextAlign(Paint.Align.CENTER);
            mRegTextPaint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float boxW = w * 0.90f;
            float boxH = h * 0.47f;
            float boxL = (w - boxW) * 0.5f;
            float boxT = h * 0.03f;
            float boxR = boxL + boxW;
            float boxB = boxT + boxH;

            /* Outer solid Dolby rectangle */
            canvas.drawRect(boxL, boxT, boxR, boxB, mFgPaint);

            /* Left and right facing white 'D' cutouts */
            float padX = boxW * 0.10f;
            float padY = boxH * 0.15f;
            float gap = boxW * 0.09f;
            float dW = (boxW - 2.0f * padX - gap) * 0.5f;
            float dTop = boxT + padY;
            float dBot = boxB - padY;
            float dH = dBot - dTop;
            float r = Math.min(dW * 0.85f, dH * 0.5f);

            /* Left D: straight left edge, curved right edge */
            float lLeft = boxL + padX;
            float lFlatRight = lLeft + Math.max(0f, dW - r);
            mLeftD.reset();
            mLeftD.moveTo(lLeft, dTop);
            mLeftD.lineTo(lFlatRight, dTop);
            mArcRect.set(lFlatRight - r, dTop, lFlatRight + r, dBot);
            mLeftD.arcTo(mArcRect, -90f, 180f, false);
            mLeftD.lineTo(lLeft, dBot);
            mLeftD.close();
            canvas.drawPath(mLeftD, mCutPaint);

            /* Right D: curved left edge, straight right edge */
            float rRight = boxR - padX;
            float rFlatLeft = rRight - Math.max(0f, dW - r);
            mRightD.reset();
            mRightD.moveTo(rRight, dTop);
            mRightD.lineTo(rFlatLeft, dTop);
            mArcRect.set(rFlatLeft - r, dTop, rFlatLeft + r, dBot);
            mRightD.arcTo(mArcRect, -90f, -180f, false);
            mRightD.lineTo(rRight, dBot);
            mRightD.close();
            canvas.drawPath(mRightD, mCutPaint);

            /* Stacked DOLBY / ATMOS labels */
            mBoldTextPaint.setTextSize(h * 0.19f);
            if (Build.VERSION.SDK_INT >= 21) {
                mBoldTextPaint.setLetterSpacing(0.06f);
                mRegTextPaint.setLetterSpacing(0.05f);
            }
            mRegTextPaint.setTextSize(h * 0.17f);
            canvas.drawText("DOLBY", w * 0.5f, boxB + h * 0.23f, mBoldTextPaint);
            canvas.drawText("ATMOS", w * 0.5f, boxB + h * 0.44f, mRegTextPaint);
        }
    }

    /** Authentic EMUI 10 pill switch (#007DFF active, #A8CAFF locked-on, #D9D9D9 off). */
    private static final class EmuiSwitchView extends View {
        private final boolean mDark;
        private boolean mChecked = true;
        private boolean mLocked = true;
        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();

        EmuiSwitchView(Context ctx, boolean dark) {
            super(ctx);
            mDark = dark;
            mThumbPaint.setColor(Color.WHITE);
            mThumbPaint.setStyle(Paint.Style.FILL);
        }

        void setState(boolean checked, boolean locked) {
            mChecked = checked;
            mLocked = locked;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = h * 0.5f;
            int trackColor;
            if (mChecked) {
                if (mLocked) {
                    trackColor = mDark ? Color.parseColor("#2A4F88") : Color.parseColor("#A8CAFF");
                } else {
                    trackColor = Color.parseColor("#007DFF");
                }
            } else {
                trackColor = mDark ? Color.parseColor("#3A3A3C") : Color.parseColor("#D9D9D9");
            }
            mTrackPaint.setColor(trackColor);
            mRect.set(0f, 0f, w, h);
            canvas.drawRoundRect(mRect, r, r, mTrackPaint);

            float inset = h * 0.11f;
            float thumbR = r - inset;
            float cx = mChecked ? (w - r) : r;
            canvas.drawCircle(cx, r, thumbR, mThumbPaint);
        }
    }

    /** Authentic EMUI 10 circular radio indicator (#007DFF blue ring + white center dot). */
    private static final class EmuiRadioView extends View {
        private final boolean mDark;
        private boolean mChecked;
        private boolean mEnabled = true;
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

        void setChecked(boolean checked, boolean enabled) {
            mChecked = checked;
            mEnabled = enabled;
            setAlpha(enabled ? 1.0f : 0.4f);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float outerR = Math.min(cx, cy) - mStrokePx;

            if (mChecked) {
                mFillPaint.setColor(Color.parseColor("#007DFF"));
                canvas.drawCircle(cx, cy, outerR, mFillPaint);
                mFillPaint.setColor(mDark ? Color.parseColor("#000000") : Color.WHITE);
                canvas.drawCircle(cx, cy, outerR * 0.42f, mFillPaint);
            } else {
                mStrokePaint.setColor(mDark ? Color.parseColor("#555558") : Color.parseColor("#C6C6C6"));
                canvas.drawCircle(cx, cy, outerR, mStrokePaint);
            }
        }
    }
}
