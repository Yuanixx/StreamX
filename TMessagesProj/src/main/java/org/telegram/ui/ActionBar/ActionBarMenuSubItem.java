package org.telegram.ui.ActionBar;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RLottieImageView;

public class ActionBarMenuSubItem extends FrameLayout {

    public AnimatedEmojiSpan.TextViewEmojis textView;
    public TextView subtextView;
    public RLottieImageView imageView;
    public boolean checkViewLeft;
    public CheckBox2 checkView;
    private ImageView rightIcon;
    private BackupImageView backupImageView;

    private int textColor;
    private int iconColor;
    private PorterDuff.Mode iconColorMode;
    private int selectorColor;

    int selectorRad = 12;
    boolean top;
    boolean bottom;

    private int itemHeight = 48;
    private int customTextLeftPad;
    private int customTextRightPad;
    private int appliedTextPadLeft;
    private int appliedTextPadRight;
    protected final Theme.ResourcesProvider resourcesProvider;
    public Runnable openSwipeBackLayout;
    private boolean hasTextIcon;

    public ActionBarMenuSubItem(Context context, boolean top, boolean bottom) {
        this(context, false, top, bottom);
    }

    public ActionBarMenuSubItem(Context context, boolean needCheck, boolean top, boolean bottom) {
        this(context, needCheck ? 1 : 0, top, bottom, null);
    }

    public ActionBarMenuSubItem(Context context, boolean top, boolean bottom, Theme.ResourcesProvider resourcesProvider) {
        this(context, 0, top, bottom, resourcesProvider);
    }

    public ActionBarMenuSubItem(Context context, boolean needCheck, boolean top, boolean bottom, Theme.ResourcesProvider resourcesProvider) {
        this(context, needCheck ? 1 : 0, top, bottom, resourcesProvider);
    }

    public ActionBarMenuSubItem(Context context, int needCheck, boolean top, boolean bottom, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.resourcesProvider = resourcesProvider;

        this.top = top;
        this.bottom = bottom;

        textColor = getThemedColor(Theme.key_actionBarDefaultSubmenuItem);
        iconColor = getThemedColor(Theme.key_actionBarDefaultSubmenuItemIcon);
        iconColorMode = PorterDuff.Mode.MULTIPLY;
        selectorColor = getThemedColor(Theme.key_dialogButtonSelector);

        updateBackground();
        setPadding(dp(18), 0, dp(18), 0);

        imageView = new RLottieImageView(context);
        imageView.setScaleType(ImageView.ScaleType.CENTER);
        imageView.setColorFilter(new PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN));
        addView(imageView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 40, Gravity.CENTER_VERTICAL | (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT)));

        textView = new AnimatedEmojiSpan.TextViewEmojis(context);
        textView.setLines(1);
        textView.setSingleLine(true);
        textView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        textView.setEllipsize(TextUtils.TruncateAt.END);
        textView.setTextColor(textColor);
        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        addView(textView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL));

        checkViewLeft = LocaleController.isRTL;
        makeCheckView(needCheck);
    }

    public void makeCheckView(int needCheck) {
        if (checkView != null) {
            removeView(checkView);
            checkView = null;
        }
        if (needCheck > 0) {
            checkView = new CheckBox2(getContext(), 26, resourcesProvider);
            checkView.setDrawUnchecked(false);
            checkView.setColor(-1, -1, Theme.key_actionBarDefaultSubmenuItem);
            checkView.setDrawBackgroundAsArc(-1);
            if (needCheck == 1) {
                checkViewLeft = !LocaleController.isRTL;
            } else {
                checkViewLeft = LocaleController.isRTL;
            }
            addView(checkView, LayoutHelper.createFrame(26, LayoutHelper.MATCH_PARENT, Gravity.CENTER_VERTICAL | (checkViewLeft ? Gravity.LEFT : Gravity.RIGHT)));
        } else {
            checkViewLeft = LocaleController.isRTL;
        }
        resetTextHorizontalPadding();
        updateTextLayoutParams();
        requestLayout();
    }

    public void setEmojiCacheType(int cacheType) {
        textView.setCacheType(cacheType);
    }

    private boolean hasLeadingIcon() {
        return hasTextIcon || (imageView.getVisibility() == VISIBLE && imageView.getDrawable() != null) || backupImageView != null && backupImageView.getVisibility() == VISIBLE;
    }

    private void computeTextMargins(int[] margins) {
        int leftMargin = 0, rightMargin = 0;
        boolean hasCheck = checkView != null && checkView.getVisibility() != GONE;
        if (hasCheck) {
            if (checkViewLeft) {
                leftMargin = Math.max(leftMargin, dp(43));
            } else {
                rightMargin = Math.max(rightMargin, dp(43));
            }
        }
        if (hasLeadingIcon()) {
            if (LocaleController.isRTL) {
                rightMargin = Math.max(rightMargin, dp(43));
            } else {
                leftMargin = Math.max(leftMargin, dp(43));
            }
        }
        if (rightIcon != null && rightIcon.getVisibility() == VISIBLE) {
            FrameLayout.LayoutParams rp = (FrameLayout.LayoutParams) rightIcon.getLayoutParams();
            int iconWidth = rp.width > 0 ? rp.width : dp(24);
            if (LocaleController.isRTL) {
                int checkOffset = hasCheck && checkViewLeft ? dp(34) : 0;
                if (rp.leftMargin != checkOffset) {
                    rp.leftMargin = checkOffset;
                    rp.rightMargin = 0;
                    rightIcon.setLayoutParams(rp);
                }
                leftMargin = Math.max(leftMargin, checkOffset + iconWidth + dp(8));
            } else {
                int checkOffset = hasCheck && !checkViewLeft ? dp(34) : 0;
                if (rp.rightMargin != checkOffset) {
                    rp.rightMargin = checkOffset;
                    rp.leftMargin = 0;
                    rightIcon.setLayoutParams(rp);
                }
                rightMargin = Math.max(rightMargin, checkOffset + iconWidth + dp(8));
            }
        }
        margins[0] = leftMargin;
        margins[1] = rightMargin;
    }

    private void resetTextHorizontalPadding() {
        customTextLeftPad = 0;
        customTextRightPad = 0;
        appliedTextPadLeft = 0;
        appliedTextPadRight = 0;
        if (textView.getPaddingLeft() != 0 || textView.getPaddingRight() != 0) {
            textView.setPadding(0, textView.getPaddingTop(), 0, textView.getPaddingBottom());
        }
    }

    private void updateTextLayoutParams() {
        // 外部直接 getTextView().setPadding(...) 时，把外部水平 padding 并入 margin（取 max 不叠加），
        // 既保留自定义缩进，又避免与图标/勾选/rightIcon 的 margin 双重累加造成文字右移或溢出。
        int currentPadL = textView.getPaddingLeft();
        int currentPadR = textView.getPaddingRight();
        if (currentPadL != appliedTextPadLeft) {
            customTextLeftPad = currentPadL;
            appliedTextPadLeft = currentPadL;
        }
        if (currentPadR != appliedTextPadRight) {
            customTextRightPad = currentPadR;
            appliedTextPadRight = currentPadR;
        }
        int[] margins = new int[2];
        computeTextMargins(margins);
        margins[0] = Math.max(margins[0], customTextLeftPad);
        margins[1] = Math.max(margins[1], customTextRightPad);
        int horizontalGravity = LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT;
        FrameLayout.LayoutParams tp = (FrameLayout.LayoutParams) textView.getLayoutParams();
        int verticalGravity = (tp.gravity & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.TOP ? Gravity.TOP : Gravity.CENTER_VERTICAL;
        if (tp.width != LayoutHelper.MATCH_PARENT || tp.leftMargin != margins[0] || tp.rightMargin != margins[1] || tp.gravity != (horizontalGravity | verticalGravity)) {
            tp.width = LayoutHelper.MATCH_PARENT;
            tp.leftMargin = margins[0];
            tp.rightMargin = margins[1];
            tp.gravity = horizontalGravity | verticalGravity;
            textView.setLayoutParams(tp);
        }
        if (subtextView != null) {
            FrameLayout.LayoutParams sp = (FrameLayout.LayoutParams) subtextView.getLayoutParams();
            if (sp.leftMargin != margins[0] || sp.rightMargin != margins[1] || sp.width != LayoutHelper.MATCH_PARENT) {
                sp.width = LayoutHelper.MATCH_PARENT;
                sp.leftMargin = margins[0];
                sp.rightMargin = margins[1];
                subtextView.setLayoutParams(sp);
            }
            if (subtextView.getPaddingLeft() != 0 || subtextView.getPaddingRight() != 0) {
                subtextView.setPadding(0, subtextView.getPaddingTop(), 0, subtextView.getPaddingBottom());
            }
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        updateTextLayoutParams();
        boolean hasSub = subtextView != null && subtextView.getVisibility() == VISIBLE;
        if (hasSub) {
            FrameLayout.LayoutParams tp = (FrameLayout.LayoutParams) textView.getLayoutParams();
            FrameLayout.LayoutParams sp = (FrameLayout.LayoutParams) subtextView.getLayoutParams();
            int horizontalGravity = LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT;
            boolean tpDirty = false, spDirty = false;
            if (tp.gravity != (horizontalGravity | Gravity.TOP) || tp.bottomMargin != 0) {
                tp.gravity = horizontalGravity | Gravity.TOP;
                tp.bottomMargin = 0;
                tpDirty = true;
            }
            if (sp.gravity != (horizontalGravity | Gravity.TOP) || sp.bottomMargin != 0) {
                sp.gravity = horizontalGravity | Gravity.TOP;
                sp.bottomMargin = 0;
                spDirty = true;
            }
            int baseHeight = dp(itemHeight);
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(baseHeight, View.MeasureSpec.EXACTLY));
            int contentHeight = textView.getMeasuredHeight() + subtextView.getMeasuredHeight() + dp(2);
            int targetHeight = Math.max(baseHeight, contentHeight + dp(16));
            int topOffset = Math.max(dp(6), (targetHeight - contentHeight) / 2);
            targetHeight = Math.max(targetHeight, topOffset * 2 + contentHeight);
            int subTop = topOffset + textView.getMeasuredHeight() + dp(2);
            if (tp.gravity != (horizontalGravity | Gravity.TOP) || tp.topMargin != topOffset || tp.bottomMargin != 0) {
                tp.gravity = horizontalGravity | Gravity.TOP;
                tp.topMargin = topOffset;
                tp.bottomMargin = 0;
                tpDirty = true;
            }
            if (sp.gravity != (horizontalGravity | Gravity.TOP) || sp.topMargin != subTop || sp.bottomMargin != 0) {
                sp.gravity = horizontalGravity | Gravity.TOP;
                sp.topMargin = subTop;
                sp.bottomMargin = 0;
                spDirty = true;
            }
            if (tpDirty) {
                textView.setLayoutParams(tp);
            }
            if (spDirty) {
                subtextView.setLayoutParams(sp);
            }
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(targetHeight, View.MeasureSpec.EXACTLY));
        } else {
            FrameLayout.LayoutParams tp = (FrameLayout.LayoutParams) textView.getLayoutParams();
            int verticalGravity = Gravity.CENTER_VERTICAL;
            if (tp.topMargin != 0 || tp.bottomMargin != 0 || (tp.gravity & Gravity.VERTICAL_GRAVITY_MASK) != verticalGravity) {
                tp.topMargin = 0;
                tp.bottomMargin = 0;
                tp.gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | verticalGravity;
                textView.setLayoutParams(tp);
            }
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(dp(itemHeight), View.MeasureSpec.EXACTLY));
            if (expandIfMultiline && textView.getLayout() != null && textView.getLayout().getLineCount() > 1) {
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(dp(itemHeight + 8), View.MeasureSpec.EXACTLY));
            }
        }
    }

    public void setItemHeight(int itemHeight) {
        this.itemHeight = itemHeight;
        requestLayout();
    }

    public void setChecked(boolean checked) {
        if (checkView == null) {
            return;
        }
        checkView.setChecked(checked, true);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setEnabled(isEnabled());
        if (checkView != null && checkView.isChecked()) {
            info.setCheckable(true);
            info.setChecked(checkView.isChecked());
            info.setClassName("android.widget.CheckBox");
        }
    }

    public void setCheckColor(int colorKey) {
        checkView.setColor(-1, -1, colorKey);
    }

    public void setRightIcon(int icon) {
        setRightIcon(icon, null);
    }

    public void setRightIcon(int icon, OnClickListener listener) {
        if (rightIcon == null) {
            rightIcon = new ImageView(getContext());
            rightIcon.setScaleType(ImageView.ScaleType.CENTER);
            rightIcon.setColorFilter(iconColor, PorterDuff.Mode.MULTIPLY);
            if (LocaleController.isRTL) {
                rightIcon.setScaleX(-1);
            }
            addView(rightIcon, LayoutHelper.createFrame(24, LayoutHelper.MATCH_PARENT, Gravity.CENTER_VERTICAL | (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT)));
        }
        setPadding(dp(18), 0, dp(18), 0);
        if (icon == 0) {
            rightIcon.setVisibility(View.GONE);
        } else {
            rightIcon.setVisibility(View.VISIBLE);
            rightIcon.setImageResource(icon);
            FrameLayout.LayoutParams rp = (FrameLayout.LayoutParams) rightIcon.getLayoutParams();
            int targetWidth = dp(listener != null ? 40 : 24);
            if (rp.width != targetWidth) {
                rp.width = targetWidth;
                rightIcon.setLayoutParams(rp);
            }
            if (listener != null) {
                rightIcon.setOnClickListener(listener);
                rightIcon.setBackground(Theme.createRadSelectorDrawable(selectorColor, 6, 0, 0, 6));
            } else {
                rightIcon.setOnClickListener(null);
                rightIcon.setBackground(null);
            }
        }
        resetTextHorizontalPadding();
        updateTextLayoutParams();
        requestLayout();
    }

    public void setTextAndIcon(CharSequence text, int icon) {
        setTextAndIcon(text, icon, null);
    }

    boolean expandIfMultiline;

    public void setMultiline() {
        setMultiline(true);
    }

    public void setMultiline(boolean changeSize) {
        textView.setLines(2);
        if (changeSize) {
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        } else {
            expandIfMultiline = true;
        }
        textView.setSingleLine(false);
        textView.setGravity(Gravity.CENTER_VERTICAL);
        requestLayout();
    }

    public void setTextAndIcon(CharSequence text, int icon, Drawable iconDrawable) {
        textView.setText(text);
        hasTextIcon = icon != 0 || iconDrawable != null;
        if (hasTextIcon) {
            if (iconDrawable != null) {
                iconResId = 0;
                imageView.setImageDrawable(iconDrawable);
            } else {
                iconResId = icon;
                imageView.setImageResource(icon);
            }
            imageView.setVisibility(VISIBLE);
        } else {
            iconResId = 0;
            imageView.setImageDrawable(null);
            imageView.setVisibility(INVISIBLE);
        }
        resetTextHorizontalPadding();
        updateTextLayoutParams();
        requestLayout();
    }

    public void setTextAndIcon(CharSequence text, ImageLocation imageLocation, String imageFilter, Drawable thumb, Object parentObject) {
        textView.setText(text);
        hasTextIcon = true;
        if (backupImageView == null) {
            backupImageView = new BackupImageView(getContext());
            backupImageView.setRoundRadius(dp(5));
            addView(backupImageView, LayoutHelper.createFrame(28, 28, Gravity.CENTER_VERTICAL | (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT)));
        }
        imageView.setVisibility(INVISIBLE);
        backupImageView.setVisibility(VISIBLE);
        backupImageView.setImage(imageLocation, imageFilter, thumb, parentObject);
        resetTextHorizontalPadding();
        updateTextLayoutParams();
        requestLayout();
    }


    public void setIconColorImage(int iconColor) {
        if (backupImageView != null) {
            backupImageView.setColorFilter(new PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN));
        }
    }

    public void setImageSize(int widthDp, int heightDp) {
        if (backupImageView != null) {
            backupImageView.setLayoutParams(LayoutHelper.createFrame(widthDp, heightDp, Gravity.CENTER_VERTICAL | (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT)));
        }
    }


    public ActionBarMenuSubItem setColors(int textColor, int iconColor) {
        setTextColor(textColor);
        setIconColor(iconColor);
        return this;
    }

    public void setTextColor(int textColor) {
        if (this.textColor != textColor) {
            textView.setTextColor(this.textColor = textColor);
        }
    }

    public void setIconColor(int iconColor) {
        setIconColor(iconColor, PorterDuff.Mode.SRC_IN);
    }

    public void setIconColor(int iconColor, PorterDuff.Mode mode) {
        if (this.iconColor != iconColor || this.iconColorMode != mode) {
            imageView.setColorFilter(new PorterDuffColorFilter(this.iconColor = iconColor, this.iconColorMode = mode));
        }
    }

    private ValueAnimator enabledAnimator;
    private boolean enabled;
    public void setEnabledByColor(boolean enabled, int colorDisabled, int colorEnabled) {
        if (enabledAnimator != null) {
            enabledAnimator.cancel();
        }
        enabledAnimator = ValueAnimator.ofFloat(this.enabled ? 1.0f : 0.0f, enabled ? 1.0f : 0.0f);
        this.enabled = enabled;
        enabledAnimator.addUpdateListener(anm -> {
            final float t = (float) anm.getAnimatedValue();
            setTextColor(ColorUtils.blendARGB(colorDisabled, colorEnabled, t));
            setIconColor(ColorUtils.blendARGB(colorDisabled, colorEnabled, t));
        });
        enabledAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                final float t = enabled ? 1.0f : 0.0f;
                setTextColor(ColorUtils.blendARGB(colorDisabled, colorEnabled, t));
                setIconColor(ColorUtils.blendARGB(colorDisabled, colorEnabled, t));
            }
        });
        enabledAnimator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        enabledAnimator.start();
    }

    public void setEnabledByColor(boolean enabled, int textColorDisabled, int iconColorDisabled, int colorEnabled) {
        if (enabledAnimator != null) {
            enabledAnimator.cancel();
        }
        enabledAnimator = ValueAnimator.ofFloat(this.enabled ? 1.0f : 0.0f, enabled ? 1.0f : 0.0f);
        this.enabled = enabled;
        enabledAnimator.addUpdateListener(anm -> {
            final float t = (float) anm.getAnimatedValue();
            setTextColor(ColorUtils.blendARGB(textColorDisabled, colorEnabled, t));
            setIconColor(ColorUtils.blendARGB(iconColorDisabled, colorEnabled, t));
        });
        enabledAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                final float t = enabled ? 1.0f : 0.0f;
                setTextColor(ColorUtils.blendARGB(textColorDisabled, colorEnabled, t));
                setIconColor(ColorUtils.blendARGB(iconColorDisabled, colorEnabled, t));
            }
        });
        enabledAnimator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        enabledAnimator.start();
    }

    private int iconResId;
    public int getIconResId() {
        return iconResId;
    }

    public void setIcon(int resId) {
        hasTextIcon = resId != 0;
        imageView.setImageResource(iconResId = resId);
        imageView.setVisibility(hasTextIcon ? VISIBLE : INVISIBLE);
        updateTextLayoutParams();
        requestLayout();
    }

    public void setIcon(Drawable drawable) {
        hasTextIcon = drawable != null;
        iconResId = 0;
        imageView.setImageDrawable(drawable);
        imageView.setVisibility(hasTextIcon ? VISIBLE : INVISIBLE);
        updateTextLayoutParams();
        requestLayout();
    }

    public void setAnimatedIcon(int resId) {
        hasTextIcon = resId != 0;
        iconResId = 0;
        imageView.setVisibility(VISIBLE);
        imageView.setAnimation(resId, 24, 24);
        updateTextLayoutParams();
        requestLayout();
    }

    public void onItemShown() {
        if (imageView.getAnimatedDrawable() != null) {
            imageView.getAnimatedDrawable().start();
        }
    }

    public void setVisibility(boolean visibility) {
        setVisibility(visibility ? View.VISIBLE : View.GONE);
    }

    public void setText(CharSequence text) {
        textView.setText(text);
    }

    public void setSubtextColor(int color) {
        if (subtextView != null) {
            subtextView.setTextColor(color);
        }
    }

    public void setSubtext(CharSequence text) {
        if (subtextView == null) {
            subtextView = new TextView(getContext());
            subtextView.setLines(1);
            subtextView.setSingleLine(true);
            subtextView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            subtextView.setEllipsize(TextUtils.TruncateAt.END);
            subtextView.setTextColor(getThemedColor(Theme.key_groupcreate_sectionText));
            subtextView.setVisibility(GONE);
            subtextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            subtextView.setPadding(0, 0, 0, 0);
            addView(subtextView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP));
        }
        boolean visible = !TextUtils.isEmpty(text);
        subtextView.setVisibility(visible ? VISIBLE : GONE);
        updateTextLayoutParams();
        subtextView.setText(text);
        requestLayout();
    }

    public AnimatedEmojiSpan.TextViewEmojis getTextView() {
        return textView;
    }

    public ImageView getImageView() {
        return imageView;
    }

    public void setSelectorColor(int selectorColor) {
        if (this.selectorColor != selectorColor) {
            this.selectorColor = selectorColor;
            updateBackground();
        }
    }

    public void updateSelectorBackground(boolean top, boolean bottom) {
        if (this.top == top && this.bottom == bottom) {
            return;
        }
        this.top = top;
        this.bottom = bottom;
        updateBackground();
    }

    public void updateSelectorBackground(boolean top, boolean bottom, int selectorRad) {
        if (this.top == top && this.bottom == bottom && this.selectorRad == selectorRad) {
            return;
        }
        this.top = top;
        this.bottom = bottom;
        this.selectorRad = selectorRad;
        updateBackground();
    }

    public void updateBackground() {
        setBackground(Theme.createRadSelectorDrawable(selectorColor, top ? selectorRad : 0, bottom ? selectorRad : 0));
    }

    private int getThemedColor(int key) {
        return Theme.getColor(key, resourcesProvider);
    }

    public CheckBox2 getCheckView() {
        return checkView;
    }

    public void openSwipeBack() {
        if (openSwipeBackLayout != null) {
            openSwipeBackLayout.run();
        }
    }

    public ImageView getRightIcon() {
        return rightIcon;
    }
}
