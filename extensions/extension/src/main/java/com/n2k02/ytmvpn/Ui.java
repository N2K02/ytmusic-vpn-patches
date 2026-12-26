package com.n2k02.ytmvpn;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The look of the Morphe settings: black, white bold icons, and titled sections. */
final class Ui {
    static final int BACKGROUND = Color.BLACK;
    static final int CARD = 0xFF212121;
    static final int TEXT = Color.WHITE;
    static final int TEXT_SECONDARY = 0xFFAAAAAA;
    static final int GOOD = 0xFF4CD07D;
    static final int WAITING = 0xFFFFC04D;
    static final int BAD = 0xFFFF6B6B;
    private static final int RIPPLE = 0x33FFFFFF;

    /** Icons on a 24 by 24 grid, drawn here because the package of the app resources can change. */
    enum Icon {BACK, PERSON, SPEED, FILE, SHIELD, REFRESH, SERVER, ADD}

    private Ui() {
    }

    static int dp(Context context, float dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context context) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    static LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static TextView text(Context context, String value, float sp, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    /** A full page with a back button and a title. The content is added below. */
    static LinearLayout page(Context context, String title, Runnable back) {
        LinearLayout page = column(context);
        page.setBackgroundColor(BACKGROUND);
        page.setFitsSystemWindows(true);

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(context, 56));
        ImageView arrow = new ImageView(context);
        arrow.setImageDrawable(new IconDrawable(context, Icon.BACK));
        arrow.setScaleType(ImageView.ScaleType.CENTER);
        arrow.setContentDescription("Back");
        arrow.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, null));
        arrow.setOnClickListener(view -> back.run());
        header.addView(arrow, new LinearLayout.LayoutParams(dp(context, 56), dp(context, 56)));
        TextView name = text(context, title, 20, TEXT, true);
        name.setAccessibilityHeading(true);
        header.addView(name);
        page.addView(header, wide());
        return page;
    }

    static TextView section(Context context, String title) {
        TextView view = text(context, title, 16, TEXT, true);
        view.setPadding(dp(context, 16), dp(context, 22), dp(context, 16), dp(context, 6));
        view.setAccessibilityHeading(true);
        return view;
    }

    /** An entry with an icon, or with an emoji in its place. */
    static View row(Context context, Icon icon, String emoji, String title, String summary, Runnable action) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(context, 56));
        row.setPadding(0, dp(context, 6), dp(context, 16), dp(context, 6));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, new android.graphics.drawable.ColorDrawable(TEXT)));
        row.setOnClickListener(view -> action.run());

        LinearLayout.LayoutParams iconSize = new LinearLayout.LayoutParams(dp(context, 54), dp(context, 24));
        if (emoji != null) {
            TextView flag = text(context, emoji, 20, TEXT, false);
            flag.setGravity(Gravity.CENTER);
            flag.setIncludeFontPadding(false);
            flag.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(flag, new LinearLayout.LayoutParams(dp(context, 54), ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            ImageView image = new ImageView(context);
            image.setImageDrawable(new IconDrawable(context, icon));
            image.setScaleType(ImageView.ScaleType.CENTER);
            row.addView(image, iconSize);
        }

        LinearLayout texts = column(context);
        texts.addView(text(context, title, 16, TEXT, false), wide());
        if (summary != null) texts.addView(text(context, summary, 14, TEXT_SECONDARY, false), wide());
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    /** A white button for the one thing that matters most right now. */
    static TextView button(Context context, String title, Runnable action) {
        TextView button = text(context, title, 15, Color.BLACK, true);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(context, 48));
        GradientDrawable shape = rounded(context, TEXT, 24);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), shape, null));
        button.setOnClickListener(view -> action.run());
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
            }
        });
        return button;
    }

    static GradientDrawable rounded(Context context, int color, float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radius));
        return shape;
    }

    static int color(TunnelPolicy.Level level) {
        switch (level) {
            case GOOD:
                return GOOD;
            case WAITING:
                return WAITING;
            case BAD:
                return BAD;
            default:
                return TEXT_SECONDARY;
        }
    }

    static final class IconDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int size;

        IconDrawable(Context context, Icon icon) {
            size = dp(context, 24);
            paint.setColor(TEXT);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.1f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            switch (icon) {
                case BACK:
                    line(20, 12, 4.5f, 12);
                    line(11, 5.5f, 4.5f, 12, 11, 18.5f);
                    break;
                case PERSON:
                    path.addCircle(12, 8, 3.8f, Path.Direction.CW);
                    path.moveTo(4.5f, 20);
                    path.cubicTo(4.5f, 12.8f, 19.5f, 12.8f, 19.5f, 20);
                    break;
                case SPEED:
                    path.addArc(3, 4.5f, 21, 22.5f, 160, 220);
                    line(12, 14, 16, 9.5f);
                    break;
                case FILE:
                    line(12, 3.5f, 12, 14.5f);
                    line(7.5f, 10.3f, 12, 14.8f, 16.5f, 10.3f);
                    line(4, 16, 4, 20, 20, 20, 20, 16);
                    break;
                case SHIELD:
                    path.moveTo(12, 3);
                    path.lineTo(19.5f, 5.8f);
                    path.lineTo(19.5f, 11.5f);
                    path.cubicTo(19.5f, 16, 16, 19.6f, 12, 21);
                    path.cubicTo(8, 19.6f, 4.5f, 16, 4.5f, 11.5f);
                    path.lineTo(4.5f, 5.8f);
                    path.close();
                    line(8.7f, 11.9f, 11.2f, 14.4f, 15.5f, 9.8f);
                    break;
                case REFRESH:
                    path.addArc(4, 4, 20, 20, -20, -300);
                    line(20, 4.5f, 19.6f, 9.4f, 14.8f, 9);
                    break;
                case ADD:
                    path.addCircle(12, 12, 8.8f, Path.Direction.CW);
                    line(12, 8, 12, 16);
                    line(8, 12, 16, 12);
                    break;
                case SERVER:
                    path.addRoundRect(3.5f, 4, 20.5f, 11, 2, 2, Path.Direction.CW);
                    path.addRoundRect(3.5f, 13, 20.5f, 20, 2, 2, Path.Direction.CW);
                    line(7.4f, 7.5f, 7.5f, 7.5f);
                    line(7.4f, 16.5f, 7.5f, 16.5f);
                    break;
            }
        }

        private void line(float... points) {
            path.moveTo(points[0], points[1]);
            for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
        }

        @Override
        public void draw(Canvas canvas) {
            canvas.save();
            canvas.translate(getBounds().left, getBounds().top);
            canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
            canvas.drawPath(path, paint);
            canvas.restore();
        }

        @Override
        public int getIntrinsicWidth() {
            return size;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
            paint.setColorFilter(filter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
