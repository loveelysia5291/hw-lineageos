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
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/**
 * 1:1 authentic Huawei EMUI 10 Dolby Atmos Settings UI for MediaPad M6 10.8 (SCM-W09).
 */
public final class DolbyAtmosActivity extends Activity {

    private boolean mDark;
    private boolean mRefreshing;
    private boolean mReceiverRegistered;
    private boolean mDeviceCbRegistered;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private AudioManager mAudioManager;

    private TextView mHeaderTitle;
    private View mOverflowBtn;
    private LinearLayout mMasterRow;
    private TextView mMasterTitle;
    private TextView mMasterSubtitle;
    private EmuiSwitchView mMasterSwitch;

    private View mModeStrip;
    private LinearLayout mModeContainer;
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

    /* Music -> Intelligent Equalizer (智慧等化器: 開闊/豐富/飽滿/關閉) */
    private View mIeqStrip;
    private LinearLayout mIeqSection;
    private LinearLayout mIeqGridContainer;
    private final LinearLayout[] mIeqCards = new LinearLayout[4];
    private final ImageView[] mIeqIcons = new ImageView[4];
    private final EmuiRadioView[] mIeqRadios = new EmuiRadioView[4];
    private final TextView[] mIeqLabels = new TextView[4];

    /* Wired / BT Music + IEQ Off -> 10-Band Graphic Equalizer (圖形等化器) */
    private View mGeqStrip;
    private LinearLayout mGeqSection;
    private ImageView mGeqResetBtn;
    private TextView mGeqDragToast;
    private final EmuiVerticalEqSlider[] mEqSliders =
            new EmuiVerticalEqSlider[DolbyController.EQ_BAND_COUNT];
    private final int[] mPendingEqProgress = new int[DolbyController.EQ_BAND_COUNT];
    private boolean mEqCommitScheduled = false;
    private final Runnable mEqCommitRunnable = () -> {
        mEqCommitScheduled = false;
        DolbyController.setEqBandsProgress(DolbyAtmosActivity.this, mPendingEqProgress);
    };

    private static final class UiStateReceiver extends BroadcastReceiver {
        private final DolbyAtmosActivity mOwner;

        UiStateReceiver(DolbyAtmosActivity owner) {
            mOwner = owner;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent != null ? intent.getAction() : null;
            if (DolbySyncService.ACTION_STREAM_DEVICES_CHANGED.equals(action)
                    || AudioManager.ACTION_HEADSET_PLUG.equals(action)) {
                DolbyController.applyAll(mOwner);
            }
            mOwner.refreshUi();
        }
    }

    private static final class ActivityDeviceCallback extends AudioDeviceCallback {
        private final DolbyAtmosActivity mOwner;

        ActivityDeviceCallback(DolbyAtmosActivity owner) {
            mOwner = owner;
        }

        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            DolbyController.applyAll(mOwner);
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            DolbyController.applyAll(mOwner);
        }
    }

    private final BroadcastReceiver mStateReceiver = new UiStateReceiver(this);
    private final AudioDeviceCallback mDeviceCallback = new ActivityDeviceCallback(this);

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        mAudioManager = getSystemService(AudioManager.class);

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
        setContentView(buildPageView());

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

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        rebuildIeqGridLayout();
        DolbyController.applyAll(this);
        refreshUi();
    }

    @SuppressWarnings("deprecation")
    private LinearLayout buildPageView() {
        mDark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int bgPage = mDark ? Color.parseColor("#000000") : Color.parseColor("#FFFFFF");
        int bgDivider = mDark ? Color.parseColor("#1FFFFFFF") : Color.parseColor("#14000000");
        int textPrimary = mDark ? Color.parseColor("#F0F0F0") : Color.parseColor("#191919");
        int textSecondary = mDark ? Color.parseColor("#999999") : Color.parseColor("#666666");

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(bgPage);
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

        /* 1. EMUI 10 Header Bar: ←  杜比全景聲  ⋮ */
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), 0, dp(10), 0);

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
        mHeaderTitle = headerTitle;
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        titleLp.setMarginStart(dp(10));
        header.addView(headerTitle, titleLp);

        OverflowDotsView overflow = new OverflowDotsView(this, textPrimary);
        applyRipple(overflow, true);
        overflow.setContentDescription("更多選項");
        overflow.setOnClickListener(v -> showOverflowMenu(v));
        mOverflowBtn = overflow;
        header.addView(overflow, new LinearLayout.LayoutParams(dp(40), dp(40)));

        page.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        /* Scrollable content area */
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        /* 2. Master Switch Row */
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
            if (mRefreshing || (!DolbyController.isHeadphoneConnected(this)
                    && !DolbyController.isAdvancedMode(this))) {
                return;
            }
            boolean next = !DolbyController.isEnabled(this);
            DolbyController.setEnabled(this, next);
            refreshUi();
        });

        content.addView(mMasterRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 3. Mode Section: 模式 (智慧 / 電影院 / 音樂) */
        mModeStrip = makeSectionStrip(bgDivider);
        content.addView(mModeStrip);

        mModeContainer = new LinearLayout(this);
        mModeContainer.setOrientation(LinearLayout.VERTICAL);

        TextView modeHeader = new TextView(this);
        modeHeader.setText("模式");
        modeHeader.setTextColor(textSecondary);
        modeHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        modeHeader.setPadding(dp(24), dp(18), dp(24), dp(6));
        mModeContainer.addView(modeHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mTitleSmart = new TextView(this);
        mSubSmart = new TextView(this);
        mRadioSmart = new EmuiRadioView(this, mDark);
        mRowSmart = buildModeRow(
                "智慧",
                "辨識內容並自動調整，以提供最佳音效",
                mTitleSmart, mSubSmart, mRadioSmart,
                DolbyController.PROFILE_SMART);
        mModeContainer.addView(mRowSmart);

        mTitleMovie = new TextView(this);
        mSubMovie = new TextView(this);
        mRadioMovie = new EmuiRadioView(this, mDark);
        mRowMovie = buildModeRow(
                "電影院",
                "逼真的環繞立體聲和更清晰的對白，讓您體驗電影和電視節目的完整效果",
                mTitleMovie, mSubMovie, mRadioMovie,
                DolbyController.PROFILE_MOVIE);
        mModeContainer.addView(mRowMovie);

        mTitleMusic = new TextView(this);
        mSubMusic = new TextView(this);
        mRadioMusic = new EmuiRadioView(this, mDark);
        mRowMusic = buildModeRow(
                "音樂",
                "音效飽滿細膩，在每個所傳遞的音符與節拍中賦予動人的力量",
                mTitleMusic, mSubMusic, mRadioMusic,
                DolbyController.PROFILE_MUSIC);
        mModeContainer.addView(mRowMusic);

        content.addView(mModeContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 4. Music Mode Intelligent Equalizer Section: 智慧等化器 (開闊/豐富/飽滿/關閉) */
        mIeqStrip = makeSectionStrip(bgDivider);
        content.addView(mIeqStrip);

        mIeqSection = new LinearLayout(this);
        mIeqSection.setOrientation(LinearLayout.VERTICAL);

        TextView ieqHeader = new TextView(this);
        ieqHeader.setText("智慧等化器");
        ieqHeader.setTextColor(textSecondary);
        ieqHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        ieqHeader.setPadding(dp(24), dp(18), dp(24), dp(8));
        mIeqSection.addView(ieqHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mIeqGridContainer = new LinearLayout(this);
        mIeqGridContainer.setOrientation(LinearLayout.VERTICAL);
        mIeqGridContainer.setPadding(dp(20), dp(4), dp(20), dp(16));
        initIeqCards();
        rebuildIeqGridLayout();
        mIeqSection.addView(mIeqGridContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        content.addView(mIeqSection, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 5. Wired / BT Music + IEQ Off Graphic Equalizer Section: 圖形等化器 */
        mGeqStrip = makeSectionStrip(bgDivider);
        content.addView(mGeqStrip);

        mGeqSection = buildGeqSection(textPrimary, textSecondary);
        content.addView(mGeqSection, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 6. Dolby Trademark Footer */
        LinearLayout footerBox = new LinearLayout(this);
        footerBox.setOrientation(LinearLayout.VERTICAL);
        footerBox.setPadding(dp(24), dp(20), dp(24), dp(28));
        TextView licenseTv = new TextView(this);
        licenseTv.setText("本產品之製造已獲杜比實驗室之許可。杜比、杜比全景聲和雙 D 符號是杜比實驗室的註冊商標。");
        licenseTv.setTextColor(textSecondary);
        licenseTv.setAlpha(0.75f);
        licenseTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        licenseTv.setLineSpacing(dp(2), 1.0f);
        footerBox.addView(licenseTv);
        content.addView(footerBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        return page;
    }

    private View makeSectionStrip(int bgDivider) {
        View strip = new View(this);
        strip.setBackgroundColor(bgDivider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.75f)));
        lp.setMarginStart(dp(24));
        lp.setMarginEnd(dp(24));
        strip.setLayoutParams(lp);
        return strip;
    }

    private void initIeqCards() {
        int[] icons = {
                R.drawable.ic_audiocapability_dolby_open,
                R.drawable.ic_audiocapability_dolby_rich,
                R.drawable.ic_audiocapability_dolby_focused,
                R.drawable.ic_audiocapability_dolby_off
        };
        String[] labels = {"開闊", "豐富", "飽滿", "關閉"};
        int[] presets = {
                DolbyController.IEQ_OPEN,
                DolbyController.IEQ_RICH,
                DolbyController.IEQ_FOCUSED,
                DolbyController.IEQ_OFF
        };

        for (int i = 0; i < 4; i++) {
            final int preset = presets[i];
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(4), dp(8), dp(4), dp(8));
            applyRipple(card, false);

            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setImageResource(icons[i]);
            mIeqIcons[i] = iv;
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(60));
            iconLp.gravity = Gravity.CENTER_HORIZONTAL;
            card.addView(iv, iconLp);

            LinearLayout labelRow = new LinearLayout(this);
            labelRow.setOrientation(LinearLayout.HORIZONTAL);
            labelRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lrLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lrLp.topMargin = dp(8);

            EmuiRadioView rv = new EmuiRadioView(this, mDark);
            mIeqRadios[i] = rv;
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(dp(18), dp(18));
            rLp.setMarginEnd(dp(4));
            labelRow.addView(rv, rLp);

            TextView tv = new TextView(this);
            tv.setText(labels[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            mIeqLabels[i] = tv;
            labelRow.addView(tv);

            card.addView(labelRow, lrLp);
            card.setOnClickListener(v -> {
                if (mRefreshing || !DolbyController.isEnabled(this)) {
                    return;
                }
                DolbyController.setIeqPreset(this, preset);
                refreshUi();
            });
            mIeqCards[i] = card;
        }
    }

    private void rebuildIeqGridLayout() {
        if (mIeqGridContainer == null) {
            return;
        }
        for (LinearLayout card : mIeqCards) {
            if (card != null && card.getParent() instanceof ViewGroup) {
                ((ViewGroup) card.getParent()).removeView(card);
            }
        }
        mIeqGridContainer.removeAllViews();

        boolean useSingleRow = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;

        if (useSingleRow) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < 4; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
                if (i > 0) {
                    lp.setMarginStart(dp(24));
                }
                row.addView(mIeqCards[i], lp);
            }
            mIeqGridContainer.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            for (int r = 0; r < 2; r++) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (r > 0) {
                    rowLp.topMargin = dp(8);
                }
                for (int c = 0; c < 2; c++) {
                    int idx = r * 2 + c;
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
                    if (c > 0) {
                        lp.setMarginStart(dp(8));
                    }
                    row.addView(mIeqCards[idx], lp);
                }
                mIeqGridContainer.addView(row, rowLp);
            }
        }
    }

    private LinearLayout buildGeqSection(int textPrimary, int textSecondary) {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);

        /* Header Row: 圖形等化器 [+ live dB badge] ... [Reset icon] */
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setPadding(dp(24), dp(16), dp(20), dp(4));

        TextView geqTitle = new TextView(this);
        geqTitle.setText("圖形等化器");
        geqTitle.setTextColor(textSecondary);
        geqTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        hdr.addView(geqTitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mGeqDragToast = new TextView(this);
        mGeqDragToast.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mGeqDragToast.setTextColor(Color.parseColor("#007DFF"));
        mGeqDragToast.setVisibility(View.INVISIBLE);
        LinearLayout.LayoutParams toastLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        toastLp.setMarginStart(dp(12));
        hdr.addView(mGeqDragToast, toastLp);

        mGeqResetBtn = new ImageView(this);
        mGeqResetBtn.setImageResource(R.drawable.ic_settings_scetion_reset);
        mGeqResetBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        mGeqResetBtn.setContentDescription("還原預設設定");
        applyRipple(mGeqResetBtn, true);
        if (mGeqResetBtn.getDrawable() != null) {
            mGeqResetBtn.getDrawable().mutate().setTint(textPrimary);
        }
        mGeqResetBtn.setOnClickListener(v -> {
            if (mRefreshing || !DolbyController.isEnabled(this)) {
                return;
            }
            mHandler.removeCallbacks(mEqCommitRunnable);
            mEqCommitScheduled = false;
            DolbyController.resetEqBands(this);
            refreshUi();
        });
        hdr.addView(mGeqResetBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));
        section.addView(hdr, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* 10-Band Vertical Sliders + Left +12 / 0 / -12 Scale */
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(4), dp(18), dp(14));

        LinearLayout barsRow = new LinearLayout(this);
        barsRow.setOrientation(LinearLayout.HORIZONTAL);
        barsRow.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(196)));

        LinearLayout leftScale = new LinearLayout(this);
        leftScale.setOrientation(LinearLayout.VERTICAL);
        leftScale.setPadding(0, dp(10), dp(4), dp(10));
        leftScale.addView(makeScaleText("+12", textSecondary, Gravity.TOP));
        leftScale.addView(makeScaleText("0", textSecondary, Gravity.CENTER_VERTICAL));
        leftScale.addView(makeScaleText("-12", textSecondary, Gravity.BOTTOM));
        barsRow.addView(leftScale, new LinearLayout.LayoutParams(
                dp(30), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout slidersContainer = new LinearLayout(this);
        slidersContainer.setOrientation(LinearLayout.HORIZONTAL);
        int[] current = DolbyController.getEqBandsProgress(this);
        System.arraycopy(current, 0, mPendingEqProgress, 0, DolbyController.EQ_BAND_COUNT);

        for (int b = 0; b < DolbyController.EQ_BAND_COUNT; b++) {
            EmuiVerticalEqSlider slider = new EmuiVerticalEqSlider(this, mDark);
            slider.setProgress(current[b]);
            slider.setListener(new EqBandListener(this, b));
            mEqSliders[b] = slider;
            slidersContainer.addView(slider, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        }
        barsRow.addView(slidersContainer, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        body.addView(barsRow);

        /* Bottom Frequency Labels aligned strictly under each slider column */
        LinearLayout freqRow = new LinearLayout(this);
        freqRow.setOrientation(LinearLayout.HORIZONTAL);
        freqRow.setPadding(dp(30), dp(4), 0, 0);
        for (int b = 0; b < DolbyController.EQ_BAND_COUNT; b++) {
            TextView freqTv = new TextView(this);
            freqTv.setText(DolbyController.EQ_BAND_LABELS[b]);
            freqTv.setGravity(Gravity.CENTER);
            freqTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            freqTv.setTextColor(textSecondary);
            freqRow.addView(freqTv, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        }
        body.addView(freqRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        section.addView(body);
        return section;
    }

    private static final class EqBandListener implements EmuiVerticalEqSlider.OnChangeListener {
        private final DolbyAtmosActivity mOwner;
        private final int mBandIdx;

        EqBandListener(DolbyAtmosActivity owner, int bandIdx) {
            mOwner = owner;
            mBandIdx = bandIdx;
        }

        @Override
        public void onProgressChanged(int progress, boolean fromUser) {
            if (!fromUser || mOwner.mRefreshing) {
                return;
            }
            mOwner.mPendingEqProgress[mBandIdx] = progress;
            mOwner.updateDragReadout(mBandIdx, progress);
            mOwner.scheduleEqCommit(false);
        }

        @Override
        public void onStopTracking(int progress) {
            mOwner.mPendingEqProgress[mBandIdx] = progress;
            if (mOwner.mGeqDragToast != null) {
                mOwner.mGeqDragToast.setVisibility(View.INVISIBLE);
            }
            mOwner.scheduleEqCommit(true);
            mOwner.updateResetButtonVisibility();
        }
    }

    private TextView makeScaleText(String text, int color, int gravity) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setAlpha(0.55f);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setGravity(Gravity.END | gravity);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void updateDragReadout(int bandIdx, int progress) {
        if (mGeqDragToast == null) {
            return;
        }
        float db = (progress - DolbyController.EQ_PROGRESS_CENTER) * DolbyController.EQ_DB_STEP;
        String sign = db > 0.05f ? "+" : "";
        String freq = DolbyController.EQ_BAND_LABELS[bandIdx];
        mGeqDragToast.setText(String.format(Locale.US, "%s Hz: %s%.1f dB", freq, sign, db));
        mGeqDragToast.setVisibility(View.VISIBLE);
    }

    private void scheduleEqCommit(boolean immediate) {
        if (immediate) {
            mHandler.removeCallbacks(mEqCommitRunnable);
            mEqCommitScheduled = false;
            DolbyController.setEqBandsProgress(this, mPendingEqProgress);
            return;
        }
        if (!mEqCommitScheduled) {
            mEqCommitScheduled = true;
            mHandler.postDelayed(mEqCommitRunnable, 80L);
        }
    }

    private void showOverflowMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        boolean advanced = DolbyController.isAdvancedMode(this);
        boolean canReset = isResetAllMenuEnabled();
        menu.getMenu().add(0, 2, 0, "進階模式").setCheckable(true).setChecked(advanced);
        menu.getMenu().add(0, 1, 1, "還原預設設定").setEnabled(canReset);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 2) {
                DolbyController.setAdvancedMode(
                        DolbyAtmosActivity.this,
                        !DolbyController.isAdvancedMode(DolbyAtmosActivity.this));
                refreshUi();
                return true;
            }
            if (item.getItemId() == 1 && isResetAllMenuEnabled()) {
                DolbyController.resetAllToDefaults(DolbyAtmosActivity.this);
                refreshUi();
                return true;
            }
            return false;
        });
        menu.show();
    }

    private boolean isResetAllMenuEnabled() {
        boolean headphone = DolbyController.isHeadphoneConnected(this);
        boolean advanced = DolbyController.isAdvancedMode(this);
        boolean enabled = DolbyController.isEnabled(this);
        int profile = DolbyController.getProfile(this);
        int ieq = DolbyController.getIeqPreset(this);
        if (profile != DolbyController.PROFILE_SMART) {
            return true;
        }
        if ((headphone || advanced) && !enabled) {
            return true;
        }
        if (ieq != DolbyController.IEQ_OFF) {
            return true;
        }
        if (advanced && DolbyController.isAnyAdvancedProfileDirty(this)) {
            return true;
        }
        return (headphone || advanced) && DolbyController.isEqChanged(this);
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
            f.addAction(DolbySyncService.ACTION_STREAM_DEVICES_CHANGED);
            f.addAction(AudioManager.ACTION_HEADSET_PLUG);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mStateReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mStateReceiver, f);
            }
            mReceiverRegistered = true;
        }
        if (mAudioManager != null && !mDeviceCbRegistered) {
            mAudioManager.registerAudioDeviceCallback(mDeviceCallback, mHandler);
            mDeviceCbRegistered = true;
        }
        DolbyController.applyAll(this);
        refreshUi();
    }

    @Override
    protected void onPause() {
        mHandler.removeCallbacks(mEqCommitRunnable);
        if (mEqCommitScheduled) {
            mEqCommitScheduled = false;
            DolbyController.setEqBandsProgress(this, mPendingEqProgress);
        }
        if (mAudioManager != null && mDeviceCbRegistered) {
            try {
                mAudioManager.unregisterAudioDeviceCallback(mDeviceCallback);
            } catch (Throwable ignored) {
            }
            mDeviceCbRegistered = false;
        }
        if (mReceiverRegistered) {
            try {
                unregisterReceiver(mStateReceiver);
            } catch (Throwable ignored) {
            }
            mReceiverRegistered = false;
        }
        super.onPause();
    }

    private void updateResetButtonVisibility() {
        if (mGeqResetBtn == null) {
            return;
        }
        boolean dirty = false;
        for (int p : mPendingEqProgress) {
            if (p != DolbyController.EQ_PROGRESS_CENTER) {
                dirty = true;
                break;
            }
        }
        mGeqResetBtn.setVisibility(dirty ? View.VISIBLE : View.INVISIBLE);
    }

    void refreshUi() {
        mRefreshing = true;
        try {
            boolean headphone = DolbyController.isHeadphoneConnected(this);
            boolean advanced = DolbyController.isAdvancedMode(this);
            boolean speakerLocked = !headphone && !advanced;
            boolean enabled = DolbyController.isEnabled(this);
            int profile = DolbyController.getProfile(this);
            int ieq = DolbyController.getIeqPreset(this);

            int textPrimary = mDark ? Color.parseColor("#F0F0F0") : Color.parseColor("#191919");
            int textSecondary = mDark ? Color.parseColor("#999999") : Color.parseColor("#666666");
            int textMuted = mDark ? Color.parseColor("#6E6E73") : Color.parseColor("#999999");

            if (mHeaderTitle != null) {
                mHeaderTitle.setText(advanced ? "杜比全景聲 (進階模式)" : "杜比全景聲");
            }

            if (speakerLocked) {
                mMasterTitle.setTextColor(textMuted);
                mMasterSubtitle.setText("擴音器模式時無法關閉");
                mMasterSubtitle.setTextColor(textMuted);
                mMasterSubtitle.setVisibility(View.VISIBLE);
                mMasterRow.setClickable(false);
                mMasterSwitch.setState(true, true);
            } else {
                mMasterTitle.setTextColor(textPrimary);
                if (!headphone && advanced) {
                    mMasterSubtitle.setText("進階模式：擴音器可關閉杜比與全模式調音");
                    mMasterSubtitle.setTextColor(textSecondary);
                    mMasterSubtitle.setVisibility(View.VISIBLE);
                } else {
                    mMasterSubtitle.setVisibility(View.GONE);
                }
                mMasterRow.setClickable(true);
                mMasterSwitch.setState(enabled, false);
            }

            if (mOverflowBtn != null) {
                mOverflowBtn.setAlpha(1.0f);
            }

            /* In authentic EMUI 10, mode cards hide when master switch is OFF */
            int modeVis = enabled ? View.VISIBLE : View.GONE;
            mModeStrip.setVisibility(modeVis);
            mModeContainer.setVisibility(modeVis);

            mTitleSmart.setTextColor(enabled ? textPrimary : textMuted);
            mTitleMovie.setTextColor(enabled ? textPrimary : textMuted);
            mTitleMusic.setTextColor(enabled ? textPrimary : textMuted);
            mSubSmart.setTextColor(enabled ? textSecondary : textMuted);
            mSubMovie.setTextColor(enabled ? textSecondary : textMuted);
            mSubMusic.setTextColor(enabled ? textSecondary : textMuted);

            mRadioSmart.setChecked(profile == DolbyController.PROFILE_SMART, enabled);
            mRadioMovie.setChecked(profile == DolbyController.PROFILE_MOVIE, enabled);
            mRadioMusic.setChecked(profile == DolbyController.PROFILE_MUSIC, enabled);

            mRowSmart.setClickable(enabled);
            mRowMovie.setClickable(enabled);
            mRowMusic.setClickable(enabled);

            /* Intelligent Equalizer: Music in stock mode; all modes when Advanced Mode is enabled */
            boolean showIeq = enabled && (advanced || profile == DolbyController.PROFILE_MUSIC);
            mIeqStrip.setVisibility(showIeq ? View.VISIBLE : View.GONE);
            mIeqSection.setVisibility(showIeq ? View.VISIBLE : View.GONE);
            if (showIeq) {
                int[] presets = {
                        DolbyController.IEQ_OPEN,
                        DolbyController.IEQ_RICH,
                        DolbyController.IEQ_FOCUSED,
                        DolbyController.IEQ_OFF
                };
                for (int i = 0; i < 4; i++) {
                    boolean selected = (ieq == presets[i]);
                    mIeqRadios[i].setChecked(selected, true);
                    mIeqLabels[i].setTextColor(textPrimary);
                    if (mIeqIcons[i].getDrawable() != null) {
                        mIeqIcons[i].getDrawable().mutate().setTint(textPrimary);
                    }
                }
            }

            /* 10-Band GEQ: Headphone + Music + IEQ Off in stock mode; any mode + route + IEQ Off in Advanced Mode */
            boolean showGeq = showIeq && (advanced || headphone) && (ieq == DolbyController.IEQ_OFF);
            mGeqStrip.setVisibility(showGeq ? View.VISIBLE : View.GONE);
            mGeqSection.setVisibility(showGeq ? View.VISIBLE : View.GONE);
            if (showGeq) {
                int[] eqBands = DolbyController.getEqBandsProgress(this);
                System.arraycopy(eqBands, 0, mPendingEqProgress, 0, DolbyController.EQ_BAND_COUNT);
                for (int b = 0; b < DolbyController.EQ_BAND_COUNT; b++) {
                    mEqSliders[b].setProgress(eqBands[b]);
                }
                updateResetButtonVisibility();
            }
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

    /** Crisp 3-dot EMUI overflow icon. */
    private static final class OverflowDotsView extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float mRadius;
        private final float mStep;

        OverflowDotsView(Context ctx, int color) {
            super(ctx);
            mPaint.setColor(color);
            mPaint.setStyle(Paint.Style.FILL);
            mRadius = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 1.75f, ctx.getResources().getDisplayMetrics());
            mStep = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 5.2f, ctx.getResources().getDisplayMetrics());
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            canvas.drawCircle(cx, cy - mStep, mRadius, mPaint);
            canvas.drawCircle(cx, cy, mRadius, mPaint);
            canvas.drawCircle(cx, cy + mStep, mRadius, mPaint);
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

            canvas.drawRect(boxL, boxT, boxR, boxB, mFgPaint);

            float padX = boxW * 0.10f;
            float padY = boxH * 0.15f;
            float gap = boxW * 0.09f;
            float dW = (boxW - 2.0f * padX - gap) * 0.5f;
            float dTop = boxT + padY;
            float dBot = boxB - padY;
            float dH = dBot - dTop;
            float r = Math.min(dW * 0.85f, dH * 0.5f);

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

    /** Authentic EMUI 10 vertical discrete EQ slider (0..240, 120 center = 0 dB). */
    private static final class EmuiVerticalEqSlider extends View {
        interface OnChangeListener {
            void onProgressChanged(int progress, boolean fromUser);
            void onStopTracking(int progress);
        }

        private final boolean mDark;
        private int mProgress = DolbyController.EQ_PROGRESS_CENTER;
        private OnChangeListener mListener;
        private boolean mDragging;

        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mScrubberPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mCenterTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();

        private final float mTrackHalfW;
        private final float mThumbR;
        private final float mRingStroke;

        EmuiVerticalEqSlider(Context ctx, boolean dark) {
            super(ctx);
            mDark = dark;
            float density = ctx.getResources().getDisplayMetrics().density;
            mTrackHalfW = 2.0f * density; /* 4dp track width matching EMUI dsb_trackWidth */
            mThumbR = 8.5f * density;
            mRingStroke = 2.2f * density;

            mTrackPaint.setColor(dark ? Color.parseColor("#38383A") : Color.parseColor("#E3E5E8"));
            mTrackPaint.setStyle(Paint.Style.FILL);

            mScrubberPaint.setColor(Color.parseColor("#007DFF"));
            mScrubberPaint.setStyle(Paint.Style.FILL);

            mThumbBgPaint.setColor(Color.WHITE);
            mThumbBgPaint.setStyle(Paint.Style.FILL);

            mThumbRingPaint.setColor(Color.parseColor("#007DFF"));
            mThumbRingPaint.setStyle(Paint.Style.STROKE);
            mThumbRingPaint.setStrokeWidth(mRingStroke);

            mCenterTickPaint.setColor(dark ? Color.parseColor("#666668") : Color.parseColor("#B8BDC4"));
            mCenterTickPaint.setStyle(Paint.Style.FILL);
        }

        void setListener(OnChangeListener listener) {
            mListener = listener;
        }

        void setProgress(int progress) {
            int clamped = Math.max(DolbyController.EQ_PROGRESS_MIN,
                    Math.min(DolbyController.EQ_PROGRESS_MAX, progress));
            if (mProgress != clamped) {
                mProgress = clamped;
                invalidate();
            }
        }

        private int yToProgress(float y) {
            float top = mThumbR + mRingStroke + getPaddingTop();
            float bot = getHeight() - mThumbR - mRingStroke - getPaddingBottom();
            if (bot <= top) {
                return DolbyController.EQ_PROGRESS_CENTER;
            }
            float frac = 1.0f - (y - top) / (bot - top);
            frac = Math.max(0.0f, Math.min(1.0f, frac));
            return Math.round(frac * DolbyController.EQ_PROGRESS_MAX);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                mDragging = true;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                int next = yToProgress(ev.getY());
                if (next != mProgress) {
                    mProgress = next;
                    invalidate();
                    if (mListener != null) {
                        mListener.onProgressChanged(mProgress, true);
                    }
                }
                return true;
            } else if (action == MotionEvent.ACTION_MOVE && mDragging) {
                int next = yToProgress(ev.getY());
                if (next != mProgress) {
                    mProgress = next;
                    invalidate();
                    if (mListener != null) {
                        mListener.onProgressChanged(mProgress, true);
                    }
                }
                return true;
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
                    && mDragging) {
                mDragging = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                int next = yToProgress(ev.getY());
                if (next != mProgress) {
                    mProgress = next;
                    invalidate();
                }
                if (mListener != null) {
                    mListener.onStopTracking(mProgress);
                }
                return true;
            }
            return super.onTouchEvent(ev);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float top = mThumbR + mRingStroke + getPaddingTop();
            float bot = getHeight() - mThumbR - mRingStroke - getPaddingBottom();
            if (bot <= top) {
                return;
            }

            /* Inactive full track */
            mRect.set(cx - mTrackHalfW, top, cx + mTrackHalfW, bot);
            canvas.drawRoundRect(mRect, mTrackHalfW, mTrackHalfW, mTrackPaint);

            /* Active blue scrubber bar from bottom up to thumb (matching VerticalDiscreteSeekBar) */
            float frac = mProgress / (float) DolbyController.EQ_PROGRESS_MAX;
            float thumbY = bot - frac * (bot - top);
            mRect.set(cx - mTrackHalfW, thumbY, cx + mTrackHalfW, bot);
            canvas.drawRoundRect(mRect, mTrackHalfW, mTrackHalfW, mScrubberPaint);

            /* Center 0 dB subtle tick behind thumb if not covered */
            float midY = (top + bot) * 0.5f;
            canvas.drawCircle(cx, midY, mTrackHalfW * 0.8f, mCenterTickPaint);

            /* Thumb */
            float r = mDragging ? mThumbR * 1.15f : mThumbR;
            canvas.drawCircle(cx, thumbY, r, mThumbBgPaint);
            canvas.drawCircle(cx, thumbY, r, mThumbRingPaint);
        }
    }
}
