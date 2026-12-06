package dev.ned.app;

import android.content.Context;
import android.graphics.Typeface;

/** The bundled monospace font. Some phones (Samsung with a custom system font) replace "monospace" by a proportional font. */
final class Fonts {
    private static Typeface mono;

    private Fonts() {}

    static synchronized Typeface mono(Context c) {
        if (mono == null) {
            try {
                mono = Typeface.createFromAsset(c.getAssets(), "fonts/mono.ttf");
            } catch (Exception e) {
                mono = Typeface.MONOSPACE;
            }
        }
        return mono;
    }
}
