/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.ActionBar;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

public final class DolbyAtmosActivity extends Activity {
    private static final int EMUI_BLUE = 0xFF007DFF;
    private static final int EMUI_BLUE_DARK = 0xFF005BBA;

    private boolean mDark;
    private int mBgColor;
    private int mCardColor;
    private int mTextPrimary;
    private int mTextSecondary;
    private int mDividerColor;
    private int mChipBg;

    private TextView mRouteBadgeView;
    private Switch mMasterSwitch;
    private LinearLayout mModeCardContainer;
    private RadioButton mRadioSmart;
    private RadioButton mRadioMovie;
    private RadioButton mRadioMusic;

    private LinearLayout mIeqCard;
    private TextView[] mIeqChips = new TextView[4];

    private LinearLayout mGeqCard;
    private Switch mGeqSwitch;
    private LinearLayout mGeqSlidersBox;
    private SeekBar[] mBandSliders = new SeekBar[DolbyController.BAND_COUNT];
    private TextView[] mBandValueLabels = new TextView[DolbyController.BAND_COUNT];

    private boolean mUpdatingUi = false;
    private boolean mReceiverRegistered = false;

    private static final class UiStateReceiver extends BroadcastReceiver {
        private final DolbyAtmosActivity mOwner;

        UiStateReceiver(DolbyAtmosActivity owner) {
            mOwner = owner;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (!mOwner.mUpdatingUi) {
                mOwner.refreshUiFromState();
            }
        }
    }

    private static final class HeroBannerLayout extends LinearLayout {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();

        HeroBannerLayout(Context ctx) {
            super(ctx);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cr = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 20, getResources().getDisplayMetrics());
            mRect.set(0, 0, getWidth(), getHeight());
            mPaint.setShader(new LinearGradient(
                    0, 0, getWidth(), getHeight(),
                    new int[]{0xFF0F1E3A, 0xFF0A3266, EMUI_BLUE_DARK},
                    null, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(mRect, cr, cr, mPaint);
            mPaint.setShader(null);
            super.onDraw(canvas);
        }
    }

    private static final class DolbyEmblemView extends View {
        private final Paint mP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();

        DolbyEmblemView(Context ctx) {
            super(ctx);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            mP.setColor(Color.WHITE);
            mP.setStyle(Paint.Style.FILL);
            mPath.reset();
            mPath.moveTo(w * 0.08f, h * 0.14f);
            mPath.lineTo(w * 0.25f, h * 0.14f);
            mPath.cubicTo(w * 0.48f, h * 0.14f, w * 0.48f, h * 0.86f, w * 0.25f, h * 0.86f);
            mPath.lineTo(w * 0.08f, h * 0.86f);
            mPath.close();
            mPath.moveTo(w * 0.92f, h * 0.14f);
            mPath.lineTo(w * 0.75f, h * 0.14f);
            mPath.cubicTo(w * 0.52f, h * 0.14f, w * 0.52f, h * 0.86f, w * 0.75f, h * 0.86f);
            mPath.lineTo(w * 0.92f, h * 0.86f);
            mPath.close();
            c.drawPath(mPath, mP);
        }
    }

    private static final class BandSeekListener implements SeekBar.OnSeekBarChangeListener {
        private final DolbyAtmosActivity mOwner;
        private final int mBandIdx;
        private final TextView mValTv;

        BandSeekListener(DolbyAtmosActivity owner, int bandIdx, TextView valTv) {
            mOwner = owner;
            mBandIdx = bandIdx;
            mValTv = valTv;
        }

        @Override
        public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            int tenthDb = progress - 120;
            mValTv.setText(formatTenthDb(tenthDb));
            if (fromUser && !mOwner.mUpdatingUi) {
                int[] bands = DolbyController.getGeqBandsTenthDb(mOwner);
                bands[mBandIdx] = tenthDb;
                DolbyController.setGeqBandsTenthDb(mOwner, bands);
            }
        }

        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {}

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
            mOwner.refreshUiFromState();
        }
    }

    private final BroadcastReceiver mStateReceiver = new UiStateReceiver(this);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            startService(new Intent(this, DolbySyncService.class));
        } catch (Throwable ignored) {
        }

        ActionBar ab = getActionBar();
        if (ab != null) {
            ab.setTitle("杜比全景聲");
            ab.setDisplayHomeAsUpEnabled(true);
        }

        initPalette();
        setContentView(buildRootLayout());
        refreshUiFromState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!mReceiverRegistered) {
            IntentFilter filter = new IntentFilter(DolbyController.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mStateReceiver, filter);
            }
            mReceiverRegistered = true;
        }
        DolbyController.applyAll(this);
        refreshUiFromState();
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

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void initPalette() {
        int uiMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        mDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);
        mBgColor = mDark ? 0xFF000000 : 0xFFF1F3F5;
        mCardColor = mDark ? 0xFF1C1D1F : 0xFFFFFFFF;
        mTextPrimary = mDark ? 0xFFE5E7EB : 0xFF18181A;
        mTextSecondary = mDark ? 0xFF9CA3AF : 0xFF666B73;
        mDividerColor = mDark ? 0xFF2C2E33 : 0xFFE6E8EB;
        mChipBg = mDark ? 0xFF2A2C30 : 0xFFF0F2F5;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable cardBg() {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(dp(18));
        gd.setColor(mCardColor);
        return gd;
    }

    private View buildRootLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(mBgColor);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(16);
        root.setPadding(padH, dp(12), padH, dp(32));

        /* 1. Huawei EMUI-style Dolby Atmos Hero Banner */
        root.addView(buildHeroBanner());

        /* 2. Master Switch Card */
        root.addView(buildMasterSwitchCard());

        /* 3. Sound Mode Selection Card (智能 / 電影 / 音樂) */
        root.addView(buildSectionHeader("音效模式"));
        root.addView(buildModeSelectionCard());

        /* 4. Intelligent Equalizer Card (關閉 / 開闊 / 豐富 / 人聲) */
        mIeqCard = buildIntelligentEqCard();
        root.addView(mIeqCard);

        /* 5. 10-Band Custom Graphic Equalizer Card (音樂模式專屬) */
        mGeqCard = buildGraphicEqCard();
        root.addView(mGeqCard);

        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private View buildHeroBanner() {
        LinearLayout banner = new HeroBannerLayout(this);
        banner.setOrientation(LinearLayout.VERTICAL);
        banner.setGravity(Gravity.CENTER_HORIZONTAL);
        banner.setPadding(dp(20), dp(22), dp(20), dp(20));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        banner.setLayoutParams(lp);

        View emblem = new DolbyEmblemView(this);
        banner.addView(emblem, new LinearLayout.LayoutParams(dp(58), dp(38)));

        TextView title = new TextView(this);
        title.setText("DOLBY ATMOS · 杜比全景聲");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        banner.addView(title, tlp);

        mRouteBadgeView = new TextView(this);
        mRouteBadgeView.setTextColor(0xFFD6E8FF);
        mRouteBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mRouteBadgeView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(6);
        banner.addView(mRouteBadgeView, rlp);

        return banner;
    }

    private View buildMasterSwitchCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        card.setLayoutParams(lp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        textCol.setLayoutParams(clp);

        TextView t = new TextView(this);
        t.setText("啟用杜比全景聲");
        t.setTextColor(mTextPrimary);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        textCol.addView(t);

        TextView sub = new TextView(this);
        sub.setText("硬體 Hi6405 DSP 與 ODM 全景聲雙引擎協同調校");
        sub.setTextColor(mTextSecondary);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        textCol.addView(sub);

        mMasterSwitch = new Switch(this);
        mMasterSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!mUpdatingUi) {
                DolbyController.setEnabled(this, isChecked);
                refreshUiFromState();
            }
        });

        card.addView(textCol);
        card.addView(mMasterSwitch);
        card.setOnClickListener(v -> mMasterSwitch.toggle());
        return card;
    }

    private TextView buildSectionHeader(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(mTextSecondary);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(dp(8), dp(10), dp(8), dp(6));
        return tv;
    }

    private View buildModeSelectionCard() {
        mModeCardContainer = new LinearLayout(this);
        mModeCardContainer.setOrientation(LinearLayout.VERTICAL);
        mModeCardContainer.setBackground(cardBg());
        mModeCardContainer.setPadding(dp(6), dp(4), dp(6), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        mModeCardContainer.setLayoutParams(lp);

        mRadioSmart = new RadioButton(this);
        mRadioMovie = new RadioButton(this);
        mRadioMusic = new RadioButton(this);

        mModeCardContainer.addView(buildModeRow(
                "智能",
                "自動辨識播放內容，動態最佳化音場空間感與人聲清晰度",
                mRadioSmart,
                DolbyController.PROFILE_SMART,
                true));
        mModeCardContainer.addView(buildModeRow(
                "電影",
                "打造環繞立體音場並強化對白清晰度，呈現劇院級臨場感",
                mRadioMovie,
                DolbyController.PROFILE_MOVIE,
                true));
        mModeCardContainer.addView(buildModeRow(
                "音樂",
                "展現豐富細膩的樂器層次與飽滿低音，支援智能與 10 段自訂等化器",
                mRadioMusic,
                DolbyController.PROFILE_MUSIC,
                false));

        return mModeCardContainer;
    }

    private View buildModeRow(String titleText, String descText, RadioButton radio,
                              int profileValue, boolean showDivider) {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(14), dp(12), dp(14));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(mTextPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        col.addView(title);

        TextView desc = new TextView(this);
        desc.setText(descText);
        desc.setTextColor(mTextSecondary);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(2);
        col.addView(desc, dlp);

        radio.setClickable(false);
        radio.setFocusable(false);

        row.addView(col);
        row.addView(radio);
        row.setOnClickListener(v -> {
            if (!DolbyController.isEnabled(this)) {
                return;
            }
            DolbyController.setProfile(this, profileValue);
            refreshUiFromState();
        });

        wrapper.addView(row);
        if (showDivider) {
            View div = new View(this);
            div.setBackgroundColor(mDividerColor);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1);
            vlp.leftMargin = dp(14);
            vlp.rightMargin = dp(14);
            wrapper.addView(div, vlp);
        }
        return wrapper;
    }

    private LinearLayout buildIntelligentEqCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(18), dp(16), dp(18), dp(18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        TextView title = new TextView(this);
        title.setText("智能等化器");
        title.setTextColor(mTextPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        card.addView(title);

        TextView sub = new TextView(this);
        sub.setText("依據音樂風格智慧調整頻譜平衡");
        sub.setTextColor(mTextSecondary);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        slp.bottomMargin = dp(14);
        card.addView(sub, slp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"關閉", "開闊", "豐富", "人聲"};
        int[] values = {
                DolbyController.IEQ_OFF,
                DolbyController.IEQ_OPEN,
                DolbyController.IEQ_RICH,
                DolbyController.IEQ_FOCUS
        };
        for (int i = 0; i < 4; i++) {
            final int val = values[i];
            TextView chip = new TextView(this);
            chip.setText(names[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            chip.setPadding(dp(8), dp(10), dp(8), dp(10));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
            if (i > 0) {
                clp.leftMargin = dp(8);
            }
            chip.setLayoutParams(clp);
            chip.setOnClickListener(v -> {
                if (!DolbyController.isEnabled(this)) {
                    return;
                }
                DolbyController.setIeq(this, val);
                refreshUiFromState();
            });
            mIeqChips[i] = chip;
            row.addView(chip);
        }
        card.addView(row);
        return card;
    }

    private LinearLayout buildGraphicEqCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(18), dp(16), dp(18), dp(18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        TextView title = new TextView(this);
        title.setText("圖形等化器（10 段自訂）");
        title.setTextColor(mTextPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleCol.addView(title);

        TextView sub = new TextView(this);
        sub.setText("32 Hz – 16 kHz 精細頻段增益（-12 dB 至 +12 dB）");
        sub.setTextColor(mTextSecondary);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        titleCol.addView(sub);

        TextView resetBtn = new TextView(this);
        resetBtn.setText("重設");
        resetBtn.setTextColor(EMUI_BLUE);
        resetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        resetBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        resetBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        resetBtn.setOnClickListener(v -> {
            DolbyController.resetGeqBands(this);
            refreshUiFromState();
        });

        mGeqSwitch = new Switch(this);
        mGeqSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (!mUpdatingUi) {
                DolbyController.setCustomGeqEnabled(this, checked);
                refreshUiFromState();
            }
        });

        headerRow.addView(titleCol);
        headerRow.addView(resetBtn);
        headerRow.addView(mGeqSwitch);
        card.addView(headerRow);

        mGeqSlidersBox = new LinearLayout(this);
        mGeqSlidersBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);
        mGeqSlidersBox.setLayoutParams(blp);

        for (int i = 0; i < DolbyController.BAND_COUNT; i++) {
            final int bandIdx = i;
            LinearLayout bRow = new LinearLayout(this);
            bRow.setOrientation(LinearLayout.HORIZONTAL);
            bRow.setGravity(Gravity.CENTER_VERTICAL);
            bRow.setPadding(0, dp(4), 0, dp(4));

            TextView freqTv = new TextView(this);
            freqTv.setText(DolbyController.BAND_LABELS[i] + " Hz");
            freqTv.setTextColor(mTextSecondary);
            freqTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            freqTv.setLayoutParams(new LinearLayout.LayoutParams(
                    dp(54), ViewGroup.LayoutParams.WRAP_CONTENT));

            SeekBar sb = new SeekBar(this);
            sb.setMax(240); /* 0..240 => -12.0 .. +12.0 dB */
            sb.setProgress(120);
            sb.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

            TextView valTv = new TextView(this);
            valTv.setText("0.0 dB");
            valTv.setTextColor(mTextPrimary);
            valTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            valTv.setGravity(Gravity.END);
            valTv.setLayoutParams(new LinearLayout.LayoutParams(
                    dp(58), ViewGroup.LayoutParams.WRAP_CONTENT));

            sb.setOnSeekBarChangeListener(new BandSeekListener(this, bandIdx, valTv));

            mBandSliders[i] = sb;
            mBandValueLabels[i] = valTv;
            bRow.addView(freqTv);
            bRow.addView(sb);
            bRow.addView(valTv);
            mGeqSlidersBox.addView(bRow);
        }

        card.addView(mGeqSlidersBox);
        return card;
    }

    private static String formatTenthDb(int tenthDb) {
        float db = tenthDb / 10.0f;
        if (tenthDb > 0) {
            return String.format(Locale.US, "+%.1f dB", db);
        }
        return String.format(Locale.US, "%.1f dB", db);
    }

    private void styleChip(TextView chip, boolean selected, boolean enabled) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(dp(14));
        if (selected && enabled) {
            gd.setColor(EMUI_BLUE);
            chip.setTextColor(Color.WHITE);
        } else {
            gd.setColor(mChipBg);
            chip.setTextColor(enabled ? mTextPrimary : mTextSecondary);
        }
        chip.setBackground(gd);
        chip.setAlpha(enabled ? 1.0f : 0.45f);
    }

    private void refreshUiFromState() {
        mUpdatingUi = true;
        try {
            boolean headphone = DolbyController.isHeadphoneConnected(this);
            boolean enabled = DolbyController.isEnabled(this);
            int profile = DolbyController.getProfile(this);
            int ieq = DolbyController.getIeq(this);
            boolean geqOn = DolbyController.isCustomGeqEnabled(this);
            int[] bands = DolbyController.getGeqBandsTenthDb(this);
            int rot = DolbyController.getDisplayRotationDegrees(this);

            if (headphone) {
                mRouteBadgeView.setText("目前輸出：外接耳機（已載入獨立耳機全景聲設定檔）");
            } else {
                mRouteBadgeView.setText("目前輸出：Harman Kardon 四聲道揚聲器 · 立體聲自動旋轉 (" + rot + "°)");
            }

            mMasterSwitch.setChecked(enabled);
            mModeCardContainer.setAlpha(enabled ? 1.0f : 0.45f);

            mRadioSmart.setChecked(profile == DolbyController.PROFILE_SMART);
            mRadioMovie.setChecked(profile == DolbyController.PROFILE_MOVIE);
            mRadioMusic.setChecked(profile == DolbyController.PROFILE_MUSIC);

            /* Intelligent EQ shown in Smart & Music modes (matching EMUI 10) */
            boolean showIeq = (profile == DolbyController.PROFILE_MUSIC
                    || profile == DolbyController.PROFILE_SMART);
            mIeqCard.setVisibility(showIeq ? View.VISIBLE : View.GONE);
            int[] ieqVals = {
                    DolbyController.IEQ_OFF,
                    DolbyController.IEQ_OPEN,
                    DolbyController.IEQ_RICH,
                    DolbyController.IEQ_FOCUS
            };
            for (int i = 0; i < 4; i++) {
                styleChip(mIeqChips[i], ieq == ieqVals[i], enabled);
            }

            /* 10-band custom GEQ shown in Music mode (matching EMUI 10) */
            mGeqCard.setVisibility(profile == DolbyController.PROFILE_MUSIC
                    ? View.VISIBLE : View.GONE);
            mGeqCard.setAlpha(enabled ? 1.0f : 0.45f);
            mGeqSwitch.setEnabled(enabled);
            mGeqSwitch.setChecked(geqOn);
            mGeqSlidersBox.setAlpha((enabled && geqOn) ? 1.0f : 0.5f);
            for (int i = 0; i < DolbyController.BAND_COUNT; i++) {
                mBandSliders[i].setEnabled(enabled);
                mBandSliders[i].setProgress(bands[i] + 120);
                mBandValueLabels[i].setText(formatTenthDb(bands[i]));
            }
        } finally {
            mUpdatingUi = false;
        }
    }
}
