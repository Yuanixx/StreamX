/*
 * Copyright (C) 2026 NagramX Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.telegram.ui.Components;

import android.content.Context;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;

import xyz.nextalone.nagram.NaConfig;

/**
 * 三点菜单内嵌的「进度条透明度」调节行。
 * 两行紧凑布局（上排左标题右百分比，下排通宽 SeekBar），任何宽度下文字与滑条互不重叠；
 * 点击行本身不关闭菜单，横向滑动 SeekBar 时禁止父容器（ScrollView / PopupSwipeBackLayout）拦截。
 */
public class VideoProgressAlphaCell extends FrameLayout {

    public interface OnAlphaChangeListener {
        void onProgressAlphaChanged(int percent);
    }

    /** 外部 LayoutParams 应使用的高度（dp）。 */
    public static final int CELL_HEIGHT_DP = 56;

    private final TextView titleView;
    private final TextView percentView;
    private final SeekBar seekBar;
    private OnAlphaChangeListener listener;
    private boolean updating;

    public VideoProgressAlphaCell(Context context, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        setMinimumWidth(AndroidUtilities.dp(196));
        setMinimumHeight(AndroidUtilities.dp(CELL_HEIGHT_DP));
        // 背景由外层 popup 绘制；自身可点击但不挂关闭菜单的点击行为，避免误触空白处关掉弹窗。
        setClickable(true);
        setFocusable(false);
        setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(6), AndroidUtilities.dp(18), AndroidUtilities.dp(4));
        setClipToPadding(false);

        int textColor = Theme.getColor(Theme.key_actionBarDefaultSubmenuItem, resourcesProvider);

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        addView(column, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout topRow = new LinearLayout(context);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        column.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, AndroidUtilities.dp(20)));

        titleView = new TextView(context);
        titleView.setText(LocaleController.getString(R.string.ProgressBarAlpha));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        titleView.setTextColor(textColor);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        percentView = new TextView(context);
        percentView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        percentView.setTextColor(textColor);
        percentView.setGravity(Gravity.CENTER_VERTICAL | Gravity.RIGHT);
        percentView.setSingleLine(true);
        percentView.setMinWidth(AndroidUtilities.dp(36));
        topRow.addView(percentView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER_VERTICAL));

        seekBar = new SeekBar(context);
        seekBar.setMinHeight(AndroidUtilities.dp(24));
        seekBar.setMax(VideoControlsRules.PROGRESS_BAR_ALPHA_MAX - VideoControlsRules.PROGRESS_BAR_ALPHA_MIN);
        seekBar.setProgressTintList(ColorStateList.valueOf(0xffffffff));
        seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x40ffffff));
        seekBar.setThumbTintList(ColorStateList.valueOf(0xffffffff));
        seekBar.setPadding(AndroidUtilities.dp(10), 0, AndroidUtilities.dp(10), 0);
        seekBar.setContentDescription(titleView.getText());
        column.addView(seekBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, AndroidUtilities.dp(24), Gravity.CENTER_HORIZONTAL, 0, 0, 0, 0));

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int percent = VideoControlsRules.clampProgressBarAlphaPercent(
                        VideoControlsRules.PROGRESS_BAR_ALPHA_MIN + progress);
                percentView.setText(percent + "%");
                if (fromUser && !updating) {
                    NaConfig.INSTANCE.getPersistentVideoProgressAlpha().setConfigInt(percent);
                    if (listener != null) {
                        listener.onProgressAlphaChanged(percent);
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });

        // 返回 false 让 SeekBar 自己处理全部滑动；仅横向位移明显超过竖向且超过 touchSlop 时禁止外层拦截，保留菜单竖向滚动。
        seekBar.setOnTouchListener(new OnTouchListener() {
            private float downX;
            private float downY;
            private boolean horizontalDrag;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                final int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    downY = event.getY();
                    horizontalDrag = false;
                } else if (action == MotionEvent.ACTION_MOVE && !horizontalDrag) {
                    final float dx = Math.abs(event.getX() - downX);
                    final float dy = Math.abs(event.getY() - downY);
                    final float slop = ViewConfiguration.get(v.getContext()).getScaledTouchSlop();
                    if (dx > slop && dx > dy) {
                        horizontalDrag = true;
                        if (v.getParent() != null) {
                            v.getParent().requestDisallowInterceptTouchEvent(true);
                        }
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    horizontalDrag = false;
                    if (v.getParent() != null) {
                        v.getParent().requestDisallowInterceptTouchEvent(false);
                    }
                }
                return false;
            }
        });

        setPercent(NaConfig.INSTANCE.getPersistentVideoProgressAlpha().Int());
    }

    public void setOnAlphaChangeListener(OnAlphaChangeListener listener) {
        this.listener = listener;
    }

    /** 同步当前配置值到 UI；不写配置、不回调 listener，避免循环。 */
    public void setPercent(int percent) {
        int clamped = VideoControlsRules.clampProgressBarAlphaPercent(percent);
        updating = true;
        try {
            seekBar.setProgress(clamped - VideoControlsRules.PROGRESS_BAR_ALPHA_MIN);
            percentView.setText(clamped + "%");
        } finally {
            updating = false;
        }
    }
}
