package pro.sketchware.ai;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.Layout;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.HorizontalScrollView;
import android.widget.TextView;

/**
 * Draws a layout of the freshly built APK inside the IDE, WITHOUT running any of the app's code:
 * resources come from the APK, views come from the IDE's own Android/AndroidX/Material classes,
 * and the app's own custom views become grey placeholder boxes. Must be called on the main thread.
 */
public final class AiUiPreview {

    public static final class Result {
        public final boolean ok;
        public final String text;
        public final Bitmap bitmap;

        Result(boolean ok, String text, Bitmap bitmap) {
            this.ok = ok;
            this.text = text;
            this.bitmap = bitmap;
        }
    }

    private static final int SCREEN_W_DP = 360;
    private static final int SCREEN_H_DP = 760;

    private AiUiPreview() {
    }

    /** @param layoutName file name without .xml, e.g. "main" */
    public static Result render(Context ide, String apkPathIn, String layoutName, boolean wantBitmap) {
        String apkPath = apkPathIn;
        try {
            // Android caches resources per file path, so a rebuilt APK at the same path would show the OLD screen.
            // Render from a uniquely named copy instead.
            java.io.File src = new java.io.File(apkPath);
            if (!src.isFile()) return new Result(false, "The built APK was not found. Build the project first.", null);
            java.io.File dir = new java.io.File(ide.getCacheDir(), "ai_preview");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            java.io.File[] old = dir.listFiles();
            if (old != null) for (java.io.File o : old) //noinspection ResultOfMethodCallIgnored
                o.delete();
            java.io.File copy = new java.io.File(dir, "p" + System.nanoTime() + ".apk");
            try (java.io.InputStream in = new java.io.FileInputStream(src);
                 java.io.OutputStream out = new java.io.FileOutputStream(copy)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            apkPath = copy.getAbsolutePath();

            PackageManager pm = ide.getPackageManager();
            PackageInfo info = pm.getPackageArchiveInfo(apkPath, 0);
            if (info == null || info.applicationInfo == null) {
                return new Result(false, "Could not read the built APK (is it built?).", null);
            }
            ApplicationInfo ai = info.applicationInfo;
            ai.sourceDir = apkPath;
            ai.publicSourceDir = apkPath;
            Resources res = pm.getResourcesForApplication(ai);
            String pkg = info.packageName;

            int layoutId = res.getIdentifier(layoutName, "layout", pkg);
            if (layoutId == 0) {
                return new Result(false, "No layout named '" + layoutName + "' in the built app. Did the build include res/layout/" + layoutName + ".xml?", null);
            }

            final Resources.Theme theme = res.newTheme();
            theme.applyStyle(android.R.style.Theme_Material_Light_NoActionBar, true);
            int appTheme = res.getIdentifier("AppTheme", "style", pkg);
            if (appTheme != 0) theme.applyStyle(appTheme, true);

            final Resources fres = res;
            Context ctx = new ContextWrapper(ide.getApplicationContext()) {
                @Override
                public Resources getResources() {
                    return fres;
                }

                @Override
                public android.content.res.AssetManager getAssets() {
                    return fres.getAssets();
                }

                @Override
                public Resources.Theme getTheme() {
                    return theme;
                }
            };

            // NOT from the activity: its inflater carries AppCompat's view factory, which turns every
            // <Button>/<TextView> into AppCompat widgets that demand an AppCompat theme. The application
            // context's inflater has no such factory.
            LayoutInflater inflater = LayoutInflater.from(ide.getApplicationContext()).cloneInContext(ctx);
            inflater.setFactory2(new PlaceholderFactory());

            FrameLayout host = new FrameLayout(ctx);
            View content;
            try {
                content = inflater.inflate(layoutId, host, false);
            } catch (Throwable t) {
                return new Result(false, "The layout '" + layoutName + "' failed to inflate (the real app would crash too): "
                        + rootCause(t), null);
            }
            host.addView(content);

            float d = ide.getResources().getDisplayMetrics().density;
            int w = Math.round(SCREEN_W_DP * d), h = Math.round(SCREEN_H_DP * d);
            host.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            host.layout(0, 0, w, h);

            AiUiReport.Node root = toNode(content, res, d, "root");
            root.x = 0;
            root.y = 0;
            String text = AiUiReport.build(layoutName, root);

            Bitmap bmp = null;
            if (wantBitmap) {
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                c.drawColor(Color.WHITE);
                host.draw(c);
            }
            return new Result(true, text, bmp);
        } catch (Throwable t) {
            return new Result(false, "Preview failed: " + rootCause(t), null);
        }
    }

    private static String rootCause(Throwable t) {
        Throwable r = t;
        while (r.getCause() != null && r.getCause() != r) r = r.getCause();
        String m = r.getMessage();
        return r.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    // ------------------------------------------------------------- view → node

    private static AiUiReport.Node toNode(View v, Resources res, float d, String fallbackId) {
        AiUiReport.Node n = new AiUiReport.Node();
        n.cls = v instanceof Placeholder ? ((Placeholder) v).shortName : v.getClass().getSimpleName();
        n.placeholder = v instanceof Placeholder;
        n.id = idName(v, res, fallbackId);
        n.x = v.getLeft() / d;
        n.y = v.getTop() / d;
        n.w = v.getWidth() / d;
        n.h = v.getHeight() / d;
        n.gone = v.getVisibility() == View.GONE;
        n.visible = v.getVisibility() == View.VISIBLE;
        n.clickable = v.isClickable();
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            n.text = String.valueOf(tv.getText());
            Layout l = tv.getLayout();
            if (l != null && l.getLineCount() > 0) {
                for (int i = 0; i < l.getLineCount(); i++) {
                    if (l.getEllipsisCount(i) > 0) {
                        n.ellipsized = true;
                        break;
                    }
                }
            }
        }
        if (v instanceof LinearLayout) {
            n.kind = ((LinearLayout) v).getOrientation() == LinearLayout.HORIZONTAL ? "linear-h" : "linear-v";
        } else if (v instanceof RelativeLayout) {
            n.kind = "relative";
        } else if (v instanceof ScrollView || v instanceof HorizontalScrollView) {
            n.kind = "scroll";
        } else if (v.getClass().getSimpleName().equals("ConstraintLayout")) {
            n.kind = "constraint";
        } else if (v instanceof FrameLayout) {
            n.kind = "frame";
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) n.add(toNode(g.getChildAt(i), res, d, ""));
        }
        return n;
    }

    private static String idName(View v, Resources res, String fallback) {
        if (v.getId() == View.NO_ID) return fallback;
        try {
            return res.getResourceEntryName(v.getId());
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ----------------------------------------------------------- placeholders

    private static final class PlaceholderFactory implements LayoutInflater.Factory2 {
        @Override
        public View onCreateView(View parent, String name, Context context, AttributeSet attrs) {
            // Plain widgets (TextView, Button, LinearLayout…) and android.* classes are inflated normally.
            // Everything else (AndroidX, Material, the app's own views) would read attribute ids that only
            // exist in the APK, or run the app's code, so it becomes a placeholder box instead.
            if (name.indexOf('.') < 0 || name.startsWith("android.")) return null;
            return new Placeholder(context, name);
        }

        @Override
        public View onCreateView(String name, Context context, AttributeSet attrs) {
            return onCreateView(null, name, context, attrs);
        }
    }

    /** Stands in for a view class we don't run. Is a FrameLayout so that it can still hold children. */
    private static final class Placeholder extends FrameLayout {
        final String shortName;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Placeholder(Context c, String full) {
            super(c);
            shortName = full.substring(full.lastIndexOf('.') + 1);
            setWillNotDraw(false);
            float d = c.getResources().getDisplayMetrics().density;
            setMinimumHeight(Math.round(24 * d));
            setMinimumWidth(Math.round(24 * d));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            paint.setColor(0xFFE8E8E8);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            paint.setColor(0xFF616161);
            paint.setTextSize(11 * getResources().getDisplayMetrics().density);
            paint.setTextAlign(Paint.Align.LEFT);
            canvas.drawText(shortName, 4 * getResources().getDisplayMetrics().density,
                    12 * getResources().getDisplayMetrics().density, paint);
        }
    }
}
