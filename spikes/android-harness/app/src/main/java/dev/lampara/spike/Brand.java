package dev.lampara.spike;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;

/**
 * Each distribution's own mark, in its own colour (res/drawable/logo_*.xml from the Simple
 * Icons collection; BlackArch's and Chimera's from their sites), shown to identify it. Marks
 * are never recoloured: one too light for a light tile (Parrot's cyan, BlackArch's glow) sits
 * on the lamp's night instead, and in the dark theme the others sit on a light badge.
 */
final class Brand {
    private Brand() {}

    /** The lamp's night: the dark body of Lampara's icon. */
    static final int NIGHT = Color.rgb(25, 23, 20);

    static int logoRes(String id) {
        switch (id) {
            case "ubuntu": return R.drawable.logo_ubuntu;
            case "debian": return R.drawable.logo_debian;
            case "alpine": return R.drawable.logo_alpine;
            case "fedora": return R.drawable.logo_fedora;
            case "arch": return R.drawable.logo_arch;
            case "kali": return R.drawable.logo_kali;
            case "parrot": return R.drawable.logo_parrot;
            case "blackarch": return R.drawable.logo_blackarch;
            case "opensuse": return R.drawable.logo_opensuse;
            case "void": return R.drawable.logo_void;
            case "rocky": return R.drawable.logo_rocky;
            case "manjaro": return R.drawable.logo_manjaro;
            case "chimera": return R.drawable.logo_chimera;
            case "docker": return R.drawable.logo_docker;
            default: return R.drawable.lamp_mark;
        }
    }

    /** The mark's own colour (its tile is a pale wash of it). */
    static int color(String id) {
        switch (id) {
            case "ubuntu": return Color.rgb(0xE9, 0x54, 0x20);
            case "debian": return Color.rgb(0xA8, 0x1D, 0x33);
            case "alpine": return Color.rgb(0x0D, 0x59, 0x7F);
            case "fedora": return Color.rgb(0x51, 0xA2, 0xDA);
            case "arch": return Color.rgb(0x17, 0x93, 0xD1);
            case "kali": return Color.rgb(0x55, 0x7C, 0x94);
            case "opensuse": return Color.rgb(0x73, 0xBA, 0x25);
            case "void": return Color.rgb(0x47, 0x80, 0x61);
            case "rocky": return Color.rgb(0x10, 0xB9, 0x81);
            case "manjaro": return Color.rgb(0x35, 0xBF, 0x5C);
            case "docker": return Color.rgb(0x24, 0x96, 0xED);
            default: return Theme.DIM;
        }
    }

    /** Marks too light for a light tile: shown on the lamp's night. */
    static boolean onNight(String id) {
        return id.equals("parrot") || id.equals("blackarch");
    }

    /** A rounded tile holding the mark: `size` dp square, the mark `mark` dp. */
    static FrameLayout tile(Context c, String id, int size, int mark) {
        FrameLayout f = new FrameLayout(c);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Theme.dp(c, size * 0.25f));
        if (onNight(id)) {
            bg.setColor(NIGHT);
        } else if (Theme.light) {
            int col = color(id);
            bg.setColor(Color.argb(24, Color.red(col), Color.green(col), Color.blue(col)));
        } else {
            // Dark theme: a light badge, as an app icon has, so dark marks (Alpine, Kali, Void)
            // keep their own colours and still show.
            bg.setColor(Color.rgb(242, 239, 234));
        }
        f.setBackground(bg);
        ImageView logo = new ImageView(c);
        Drawable d = c.getDrawable(logoRes(id));
        logo.setImageDrawable(d);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        // Raster marks carry their own margins: a little larger.
        int m = id.equals("blackarch") ? Math.round(mark * 1.35f) : mark;
        f.addView(logo, new FrameLayout.LayoutParams(Theme.dp(c, m), Theme.dp(c, m), Gravity.CENTER));
        f.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return f;
    }
}
