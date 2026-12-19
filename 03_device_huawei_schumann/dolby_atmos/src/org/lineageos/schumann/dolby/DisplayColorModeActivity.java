/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.schumann.dolby;

import android.app.ActionBar;
import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.widget.TextView;

public final class DisplayColorModeActivity extends Activity {
    private static final int EMUI_BLUE = 0xFF007DFF;

    private boolean mDark;
    private int mBgColor;
    private int mCardColor;
    private int mTextPrimary;
    private int mTextSecondary;
    private int mDividerColor;
    private int mChipBg;

    private RadioButton mRadioStandard;
    private RadioButton mRadioVivid;
    private TextView[] mTempChips = new TextView[3];
    private SeekBar mTempSeekBar;
    private TextView mTempValueText;
    private boolean mUpdatingUi = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ActionBar ab = getActionBar();
        if (ab != null) {
            ab.setTitle("色彩調節與色溫");
            ab.setDisplayHomeAsUpEnabled(true);
        }

        initPalette();
        setContentView(buildRootLayout());
        DisplayColorController.applyAll(this);
        refreshUi();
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
        root.setPadding(dp(16), dp(12), dp(16), dp(32));

        /* Live Gamut & White-Point Preview Swatch Card */
        root.addView(buildColorPreviewCard());

        /* Color Mode Section: 標準 / 鮮豔 */
        root.addView(buildSectionHeader("色彩模式"));
        root.addView(buildColorModeCard());

        /* Color Temperature Section: 預設 / 暖色 / 冷色 + 微調滑桿 */
        root.addView(buildSectionHeader("色溫"));
        root.addView(buildColorTempCard());

        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private static final class ColorPreviewView extends View {
        private final Paint mP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mR = new RectF();
        private final int[] mSwatches = {
                0xFFE53935, 0xFFFB8C00, 0xFFFDD835,
                0xFF43A047, 0xFF00ACC1, 0xFF1E88E5, 0xFF8E24AA
        };

        ColorPreviewView(android.content.Context ctx) {
            super(ctx);
        }

        private int dpLocal(int v) {
            return Math.round(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            mR.set(0, 0, w, h);
            mP.setShader(new LinearGradient(
                    0, 0, w, h * 0.65f,
                    new int[]{0xFF16243B, 0xFF23456E, 0xFF3E6F9E},
                    null, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(mR, dpLocal(20), dpLocal(20), mP);
            mP.setShader(null);

            float pad = dpLocal(16);
            float barTop = h * 0.56f;
            float barH = dpLocal(14);
            mR.set(pad, barTop, w - pad, barTop + barH);
            mP.setShader(new LinearGradient(
                    pad, 0, w - pad, 0,
                    new int[]{0xFFFFE4C4, 0xFFFFFFFF, 0xFFDCEEFF},
                    null, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(mR, dpLocal(7), dpLocal(7), mP);
            mP.setShader(null);

            float swTop = barTop + barH + dpLocal(12);
            float swH = h - swTop - dpLocal(14);
            float gap = dpLocal(8);
            float swW = (w - pad * 2 - gap * (mSwatches.length - 1)) / mSwatches.length;
            for (int i = 0; i < mSwatches.length; i++) {
                float l = pad + i * (swW + gap);
                mR.set(l, swTop, l + swW, swTop + swH);
                mP.setColor(mSwatches[i]);
                canvas.drawRoundRect(mR, dpLocal(8), dpLocal(8), mP);
            }

            mP.setColor(Color.WHITE);
            mP.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 15, getResources().getDisplayMetrics()));
            mP.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            canvas.drawText("2560 × 1600 2K 顯示器硬體色彩預覽", pad, dpLocal(32), mP);

            mP.setColor(0xFFD0E3FA);
            mP.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 12, getResources().getDisplayMetrics()));
            mP.setTypeface(Typeface.DEFAULT);
            canvas.drawText("Kirin 980 DSS 36-bit 3D GMP + 12-bit XCC 硬體色彩引擎", pad, dpLocal(52), mP);
        }
    }

    private static final class TempSeekListener implements SeekBar.OnSeekBarChangeListener {
        private final DisplayColorModeActivity mOwner;

        TempSeekListener(DisplayColorModeActivity owner) {
            mOwner = owner;
        }

        @Override
        public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            int slider = progress - 100;
            mOwner.updateTempLabel(slider);
            if (fromUser && !mOwner.mUpdatingUi) {
                DisplayColorController.setCustomTempSlider(mOwner, slider);
            }
        }

        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {}

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
            mOwner.refreshUi();
        }
    }

    private View buildColorPreviewCard() {
        View preview = new ColorPreviewView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(156));
        lp.bottomMargin = dp(8);
        preview.setLayoutParams(lp);
        return preview;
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

    private View buildColorModeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(6), dp(4), dp(6), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);

        mRadioStandard = new RadioButton(this);
        mRadioVivid = new RadioButton(this);

        card.addView(buildModeRow(
                "標準",
                "套用華為原廠 BOE / Innolux 17×17×17 3D LUT (sRGB) 精準色彩校正，呈現真實自然色準",
                mRadioStandard,
                DisplayColorController.MODE_STANDARD_SRGB,
                true));
        card.addView(buildModeRow(
                "鮮豔",
                "釋放 2K IPS 廣色域面板原生色彩空間，色彩更飽滿生動",
                mRadioVivid,
                DisplayColorController.MODE_VIVID,
                false));

        return card;
    }

    private View buildModeRow(String titleText, String descText, RadioButton radio,
                              int modeVal, boolean showDivider) {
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
            DisplayColorController.setColorMode(this, modeVal);
            refreshUi();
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

    private View buildColorTempCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg());
        card.setPadding(dp(18), dp(16), dp(18), dp(18));

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = {"預設", "暖色", "冷色"};
        int[] presets = {
                DisplayColorController.TEMP_DEFAULT,
                DisplayColorController.TEMP_WARM,
                DisplayColorController.TEMP_COOL
        };
        for (int i = 0; i < 3; i++) {
            final int preset = presets[i];
            TextView chip = new TextView(this);
            chip.setText(labels[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            chip.setPadding(dp(10), dp(10), dp(10), dp(10));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
            if (i > 0) clp.leftMargin = dp(10);
            chip.setLayoutParams(clp);
            chip.setOnClickListener(v -> {
                DisplayColorController.setTempPreset(this, preset);
                refreshUi();
            });
            mTempChips[i] = chip;
            chipRow.addView(chip);
        }
        card.addView(chipRow);

        LinearLayout sliderHeader = new LinearLayout(this);
        sliderHeader.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams shlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shlp.topMargin = dp(16);
        sliderHeader.setLayoutParams(shlp);

        TextView warmLabel = new TextView(this);
        warmLabel.setText("偏暖");
        warmLabel.setTextColor(mTextSecondary);
        warmLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);

        mTempValueText = new TextView(this);
        mTempValueText.setGravity(Gravity.CENTER);
        mTempValueText.setTextColor(mTextPrimary);
        mTempValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mTempValueText.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        TextView coolLabel = new TextView(this);
        coolLabel.setText("偏冷");
        coolLabel.setTextColor(mTextSecondary);
        coolLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);

        sliderHeader.addView(warmLabel);
        sliderHeader.addView(mTempValueText);
        sliderHeader.addView(coolLabel);
        card.addView(sliderHeader);

        mTempSeekBar = new SeekBar(this);
        mTempSeekBar.setMax(200); /* 0..200 => -100 (warm) .. +100 (cool) */
        mTempSeekBar.setProgress(100);
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sblp.topMargin = dp(4);
        mTempSeekBar.setLayoutParams(sblp);
        mTempSeekBar.setOnSeekBarChangeListener(new TempSeekListener(this));
        card.addView(mTempSeekBar);

        return card;
    }

    private void updateTempLabel(int slider) {
        if (slider == 0) {
            mTempValueText.setText("標準白點 (6500K)");
        } else if (slider < 0) {
            mTempValueText.setText("暖色溫 (" + slider + ")");
        } else {
            mTempValueText.setText("冷色溫 (+" + slider + ")");
        }
    }

    private void styleChip(TextView chip, boolean selected) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(dp(14));
        if (selected) {
            gd.setColor(EMUI_BLUE);
            chip.setTextColor(Color.WHITE);
        } else {
            gd.setColor(mChipBg);
            chip.setTextColor(mTextPrimary);
        }
        chip.setBackground(gd);
    }

    private void refreshUi() {
        mUpdatingUi = true;
        try {
            int mode = DisplayColorController.getColorMode(this);
            int preset = DisplayColorController.getTempPreset(this);
            int slider = DisplayColorController.getTempSlider(this);

            mRadioStandard.setChecked(mode == DisplayColorController.MODE_STANDARD_SRGB);
            mRadioVivid.setChecked(mode == DisplayColorController.MODE_VIVID);

            styleChip(mTempChips[0], preset == DisplayColorController.TEMP_DEFAULT);
            styleChip(mTempChips[1], preset == DisplayColorController.TEMP_WARM);
            styleChip(mTempChips[2], preset == DisplayColorController.TEMP_COOL);

            mTempSeekBar.setProgress(slider + 100);
            updateTempLabel(slider);
        } finally {
            mUpdatingUi = false;
        }
    }
}
