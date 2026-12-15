// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small, native view vocabulary shared by the library, episodes and player. */
final class Design {
    static final int ALL = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int AUTO = ViewGroup.LayoutParams.WRAP_CONTENT;
    final Context context;
    final boolean dark;
    final int bg, card, text, muted, accent, tint, buttonText, outline, error;
    final float density;

    Design(Context context) {
        this.context = context;
        density = context.getResources().getDisplayMetrics().density;
        dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        bg = context.getColor(R.color.background);
        accent = context.getColor(R.color.accent);
        card = dark ? 0xFF20202B : 0xFFFFFFFF;
        text = dark ? 0xFFF6F4FC : 0xFF1E1C2A;
        muted = dark ? 0xFFB8B8CC : 0xFF615F74;
        tint = dark ? 0xFF363053 : 0xFFEBE7FF;
        buttonText = dark ? 0xFF25195C : 0xFFFFFFFF;
        outline = dark ? 0xFF403E4D : 0xFFDEDBEA;
        error = dark ? 0xFFFFAAA7 : 0xFFAA2E36;
    }

    int dp(int value) { return value < 0 ? value : Math.round(density * value); }

    LinearLayout box(boolean horizontal) {
        LinearLayout l = new LinearLayout(context);
        l.setOrientation(horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        l.setGravity(horizontal ? Gravity.CENTER_VERTICAL : Gravity.START);
        return l;
    }

    <T extends View> T add(LinearLayout parent, T view, int width, int height, float weight) {
        parent.addView(view, new LinearLayout.LayoutParams(dp(width), dp(height), weight));
        return view;
    }

    <T extends View> T line(LinearLayout parent, T view) { return add(parent, view, ALL, AUTO, 0); }

    void gap(LinearLayout parent, int size) {
        boolean h = parent.getOrientation() == LinearLayout.HORIZONTAL;
        add(parent, new View(context), h ? size : 1, h ? 1 : size, 0);
    }

    void pad(View v, int x, int y) { v.setPadding(dp(x), dp(y), dp(x), dp(y)); }

    TextView label(String value, int sp, int color, boolean bold) {
        TextView t = new TextView(context);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(dp(2), 1f);
        t.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return t;
    }

    TextView title(String value, int sp, int color, int lines) {
        TextView t = label(value, sp, color, true);
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    GradientDrawable rounded(int fill, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    void tap(View view, int fill, int radius, String description, Runnable action) {
        ColorStateList ripple = ColorStateList.valueOf(dark ? 0x25FFFFFF : 0x170F0F21);
        view.setBackground(new RippleDrawable(ripple, rounded(fill, radius), rounded(Color.WHITE, radius)));
        view.setFocusable(true);
        view.setMinimumHeight(dp(48));
        if (description != null) view.setContentDescription(description);
        view.setOnClickListener(v -> action.run());
    }

    Button cta(String label, Runnable action) {
        Button b = new Button(context, null, android.R.attr.borderlessButtonStyle);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(16);
        b.setTextColor(buttonText);
        b.setTransformationMethod(null);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setStateListAnimator(null);
        b.setMinHeight(dp(52));
        b.setGravity(Gravity.CENTER);
        pad(b, 14, 14);
        tap(b, accent, 17, null, action);
        return b;
    }

    Symbol symbol(String name, int paint) { return new Symbol(context, name, paint); }

    Symbol action(String glyph, String name, int ink, int fill, Runnable onClick) {
        Symbol icon = symbol(glyph, ink);
        tap(icon, fill, 50, name, onClick);
        return icon;
    }

    static final class Symbol extends View {
        String glyph;
        final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        public Symbol(Context context) { this(context,"play",context.getColor(R.color.accent)); }

        Symbol(Context context, String glyph, int color) {
            super(context);
            this.glyph = glyph;
            pen.setColor(color);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
        }

        void set(String name, String description) {
            if (!name.equals(glyph)) { glyph = name; invalidate(); }
            if (!TextUtils.equals(getContentDescription(), description)) setContentDescription(description);
        }

        @Override public CharSequence getAccessibilityClassName() {
            return isClickable() ? "android.widget.Button" : super.getAccessibilityClassName();
        }

        @Override protected void onDraw(Canvas canvas) {
            float size = Math.min(getWidth(), getHeight());
            float d = getResources().getDisplayMetrics().density;
            float s = Math.min(size, Math.max(d*23f, size * 0.53f)) / 24;
            if ("back15".equals(glyph) || "ahead30".equals(glyph)) s = Math.min(size, 34*d)/24;
            canvas.save();
            canvas.translate(getWidth() / 2f - s * 12f, getHeight() / 2f - s * 12f);
            canvas.scale(s, s);
            pen.setStrokeWidth(1.95f);
            pen.setStyle(Paint.Style.STROKE);
            path.rewind();
            switch (glyph) {
                case "add":
                    canvas.drawLine(4,12,20,12,pen); canvas.drawLine(12,4,12,20,pen); break;
                case "back":
                    canvas.drawLine(4,12,20,12,pen);
                    path.moveTo(11,5); path.lineTo(4,12); path.lineTo(11,19); break;
                case "left":
                case "right":
                    path.moveTo(9,6); path.lineTo(15,12); path.lineTo(9,18); break;
                case "down":
                    path.moveTo(5,9); path.lineTo(12,16); path.lineTo(19,9); break;
                case "more":
                    pen.setStyle(Paint.Style.FILL);
                    for (int i=0;i<3;i++) canvas.drawCircle(5+i*7,12,1.8f,pen);
                    break;
                case "refresh":
                    canvas.drawArc(3,3,21,21,-9,325,false,pen);
                    path.moveTo(13,6); path.lineTo(19,6); path.lineTo(19,0.95f);
                    break;
                case "subscriptions":
                    canvas.drawRoundRect(3,8,21,21,3,3,pen);
                    canvas.drawLine(6,4,18,4,pen);
                    canvas.drawLine(8,14,8,15,pen); canvas.drawLine(12,12,12,17,pen);
                    canvas.drawLine(16,14,16,15,pen);
                    break;
                case "feed":
                    for (int i=0;i<3;i++) {
                        canvas.drawLine(4,5+7*i,5,5+7*i,pen);
                        canvas.drawLine(10,5+7*i,i==2?16:21,5+7*i,pen);
                    }
                    break;
                case "pause":
                    pen.setStyle(Paint.Style.FILL);
                    canvas.drawRoundRect(5,4,10,20,1.5f,1.5f,pen);
                    canvas.drawRoundRect(14,4,19,20,1.5f,1.5f,pen);
                    break;
                case "stop":
                    pen.setStyle(Paint.Style.FILL); canvas.drawRoundRect(5,5,19,19,2,2,pen); break;
                case "play":
                    pen.setStyle(Paint.Style.FILL);
                    path.moveTo(6,4.7f); path.quadTo(6,2.1f,8.4f,3.55f);
                    path.lineTo(20,10.55f); path.quadTo(22.4f,12,20,13.45f);
                    path.lineTo(8.4f,20.45f); path.quadTo(6,21.9f,6,19.3f); path.close();
                    break;
                case "back15":
                case "ahead30":
                    boolean back = "back15".equals(glyph);
                    pen.setStrokeWidth(1.55f);
                    canvas.save();
                    if (!back) canvas.scale(-1,1,12,12);
                    canvas.drawArc(3,4,21,22,-90,305,false,pen);
                    path.moveTo(15,1); path.lineTo(12,4); path.lineTo(15,7);
                    canvas.drawPath(path,pen); path.rewind();
                    canvas.restore();
                    pen.setStyle(Paint.Style.FILL);
                    pen.setTypeface(Typeface.DEFAULT_BOLD);
                    pen.setTextSize(8);
                    pen.setTextAlign(Paint.Align.CENTER);
                    canvas.drawText(back?"15":"30",12,16,pen);
                    break;
            }
            canvas.drawPath(path,pen);
            canvas.restore();
        }
    }

    /** Original, local covers: a stable palette per show, no thumbnail tracking. */
    static final class Artwork extends View {
        private static final int[][] PALETTES = {
            {0xFF4934B8,0xFF8662EA,0xFFA8F4D7}, {0xFF075264,0xFF159781,0xFFD8FC94},
            {0xFFA32D4A,0xFFE7724D,0xFFFFE997}, {0xFF233F8B,0xFF407EDE,0xFFFFB395},
            {0xFF70309C,0xFFCC6190,0xFFFDE293}
        };
        final int[] colors;
        final int seed;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path clip = new Path();
        final boolean banner;
        Shader shader;

        public Artwork(Context context) { this(context,null,false); }

        Artwork(Context context, String key, boolean banner) {
            super(context);
            this.banner = banner;
            seed = key == null ? 0 : key.hashCode();
            colors = PALETTES[Math.floorMod(seed, PALETTES.length)];
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            shader = new LinearGradient(0,h,w,0,colors[0],colors[1],Shader.TileMode.CLAMP);
            clip.rewind();
            float radius = Math.min(w,h) * .19f;
            clip.addRoundRect(0,0,w,h,radius,radius,Path.Direction.CW);
        }

        @Override protected void onDraw(Canvas c) {
            float w=getWidth(), h=getHeight(), s=Math.min(w,h);
            c.save();
            c.clipPath(clip);
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(shader);
            c.drawRect(0,0,w,h,paint);
            paint.setShader(null);
            paint.setColor(0x20FFFFFF);
            c.drawCircle(.96f*w,.14f*h,.59f*s,paint);
            paint.setColor(0x210E1245);
            c.drawCircle(.06f*w,.93f*h,.53f*s,paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(.009f*s);
            paint.setColor(0x4DFFFFFF);
            for (int i=0; i<4; i++) c.drawCircle(.03f*w,1.19f*h,(.52f+i*.11f)*s,paint);
            if (banner) {
                c.drawCircle(w*.87f,h*.63f,.24f*s,paint);
                c.drawCircle(w*.87f,h*.63f,.38f*s,paint);
            }
            paint.setStrokeCap(Paint.Cap.ROUND);
            float[] heights = {.08f,.23f,.47f,.29f,.59f,.16f,.33f,.13f,.06f};
            int n = banner ? 13 : 7;
            for (int i=0; i<n; i++) {
                float x = w*.5f+(i-n/2)*s*.097f;
                float bar = heights[Math.floorMod(seed+i+(banner?3:0),heights.length)];
                if (banner && (i < 2 || i > 10)) bar *= .48f;
                paint.setColor(i == n/2+1 ? colors[2] : Color.WHITE);
                paint.setStrokeWidth(.054f*s);
                c.drawLine(x,(h-bar*s)*.5f,x,(h+bar*s)*.5f,paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(colors[2]);
            c.drawCircle(.79f*w,.17f*h,.043f*s,paint);
            c.restore();
        }
    }
}
