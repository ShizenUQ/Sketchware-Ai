package pro.sketchware.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Turns a measured view tree into a short text report for the AI: a list of layout problems first
 * (misaligned rows, overlaps, clipped or cut-off text, tiny tap targets), then a compact tree.
 * Pure Java so it can be tested without Android. All sizes are in dp.
 */
public final class AiUiReport {

    public static final int MAX_ISSUES = 14;
    public static final int MAX_TREE_LINES = 70;

    public static final class Node {
        public String id = "";
        public String cls = "";
        public String text = "";
        /** "linear-h", "linear-v", "frame", "relative", "constraint", "scroll", "other" */
        public String kind = "other";
        public float x, y, w, h;      // relative to the PARENT
        public boolean visible = true;
        public boolean gone;
        public boolean ellipsized;
        public boolean clickable;
        public boolean placeholder;   // custom class we can't draw (shown as a grey box)
        public final List<Node> children = new ArrayList<>();
        Node parent;

        public Node add(Node c) {
            c.parent = this;
            children.add(c);
            return c;
        }

        String label() {
            return cls + (id.isEmpty() ? "" : "#" + id);
        }
    }

    private AiUiReport() {
    }

    public static String build(String screen, Node root) {
        List<String> issues = new ArrayList<>();
        check(root, issues);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "SCREEN %s drawn at %.0fx%.0f dp\n", screen, root.w, root.h));
        if (issues.isEmpty()) {
            sb.append("ISSUES: none found by the automatic checks (still check the tree against what you intended).\n");
        } else {
            sb.append("ISSUES (").append(issues.size()).append("):\n");
            for (int i = 0; i < Math.min(issues.size(), MAX_ISSUES); i++) sb.append("- ").append(issues.get(i)).append('\n');
            if (issues.size() > MAX_ISSUES) sb.append("- … ").append(issues.size() - MAX_ISSUES).append(" more\n");
        }
        sb.append("TREE (x,y relative to parent; w x h in dp):\n");
        int[] count = {0};
        tree(root, 0, sb, count);
        if (count[0] > MAX_TREE_LINES) sb.append("… ").append(count[0] - MAX_TREE_LINES).append(" more views not shown\n");
        return sb.toString().trim();
    }

    // ------------------------------------------------------------------ tree

    private static void tree(Node n, int depth, StringBuilder sb, int[] count) {
        if (n.gone) return;
        count[0]++;
        if (count[0] <= MAX_TREE_LINES) {
            for (int i = 0; i < depth; i++) sb.append("  ");
            sb.append(String.format(Locale.US, "%s [%.0f,%.0f %.0fx%.0f]", n.label(), n.x, n.y, n.w, n.h));
            if (!n.visible) sb.append(" INVISIBLE");
            if (n.placeholder) sb.append(" (custom view, not drawn)");
            if (!n.text.isEmpty()) sb.append(" \"").append(shorten(n.text, 28)).append('"');
            sb.append('\n');
        }
        for (Node c : n.children) tree(c, depth + 1, sb, count);
    }

    private static String shorten(String s, int max) {
        s = s.replace("\n", " ");
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    // ---------------------------------------------------------------- checks

    private static void check(Node n, List<String> out) {
        if (n.gone) return;
        if (n.visible) checkSelf(n, out);
        checkChildren(n, out);
        for (Node c : n.children) check(c, out);
    }

    private static void checkSelf(Node n, List<String> out) {
        boolean content = !n.text.isEmpty() || !n.children.isEmpty() || n.cls.equals("ImageView")
                || n.cls.equals("Button") || n.cls.equals("TextView") || n.cls.equals("ImageButton");
        if ((n.w <= 0.5f || n.h <= 0.5f) && content && !n.placeholder) {
            out.add(n.label() + " has zero size (" + fmt(n.w) + "x" + fmt(n.h) + "), it is invisible on screen. Check layout_width/height and weights.");
        }
        if (n.ellipsized) out.add(n.label() + " text is cut off with “…” (\"" + shorten(n.text, 24) + "\"). Give it more width, fewer characters, or wrap it.");
        if (n.clickable && n.w > 0 && n.h > 0 && (n.w < 40 || n.h < 40) && n.children.isEmpty()) {
            out.add(n.label() + " is a tap target of only " + fmt(n.w) + "x" + fmt(n.h) + "dp (aim for 48dp).");
        }
        Node p = n.parent;
        if (p != null && !p.placeholder && p.w > 0 && p.h > 0 && !"scroll".equals(p.kind) && n.w > 0 && n.h > 0) {
            float over = Math.max(Math.max(-n.x, n.x + n.w - p.w), Math.max(-n.y, n.y + n.h - p.h));
            if (over > 3) {
                out.add(n.label() + " sticks out of " + p.label() + " by " + fmt(over) + "dp, so part of it is clipped or off screen.");
            }
        }
    }

    private static void checkChildren(Node p, List<String> out) {
        if (p.placeholder) return; // children of a view we can't draw have meaningless positions
        List<Node> kids = new ArrayList<>();
        for (Node c : p.children) if (!c.gone && c.visible && c.w > 0 && c.h > 0) kids.add(c);
        if (kids.size() < 2) return;

        if (p.kind.equals("linear-h")) {
            float minC = Float.MAX_VALUE, maxC = -Float.MAX_VALUE;
            Node lo = null, hi = null;
            for (Node c : kids) {
                float cy = c.y + c.h / 2f;
                if (cy < minC) {
                    minC = cy;
                    lo = c;
                }
                if (cy > maxC) {
                    maxC = cy;
                    hi = c;
                }
            }
            if (maxC - minC > 6 && lo != null && hi != null) {
                out.add("Row " + p.label() + " is not vertically centered: " + lo.label() + " is centered at y=" + fmt(minC)
                        + " but " + hi.label() + " at y=" + fmt(maxC) + ". Add android:gravity=\"center_vertical\" on the row or layout_gravity on the items.");
            }
        }

        boolean stack = p.kind.equals("linear-h") || p.kind.equals("linear-v");
        int reported = 0;
        for (int i = 0; i < kids.size() && reported < 2; i++) {
            for (int j = i + 1; j < kids.size() && reported < 2; j++) {
                Node a = kids.get(i), b = kids.get(j);
                float ox = Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x);
                float oy = Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y);
                if (ox <= 4 || oy <= 4) continue;
                float smaller = Math.min(a.w * a.h, b.w * b.h);
                boolean heavy = ox * oy > 0.3f * smaller;
                if (stack || heavy) {
                    out.add(a.label() + " and " + b.label() + " overlap by " + fmt(ox) + "x" + fmt(oy) + "dp inside " + p.label()
                            + (stack ? "." : " (fine only if layered on purpose)."));
                    reported++;
                }
            }
        }
    }

    private static String fmt(float f) {
        return String.format(Locale.US, "%.0f", f);
    }
}
