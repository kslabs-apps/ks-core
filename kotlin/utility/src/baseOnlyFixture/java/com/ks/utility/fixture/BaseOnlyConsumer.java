package com.ks.utility.fixture;

import com.ks.utility.appupdate.Sha256;
import com.ks.utility.lang.LanguageRules;
import com.ks.utility.theme.ThemeMode;

/**
 * AST-038: an app that takes only com.ks:utility (the base) compiles against its three helpers
 * with nothing else on the classpath; checkResolvedGraphs proves no engine (archive, file, PDF,
 * media, playback, UI) is there. Never shipped: a source set of its own, not part of the jar.
 */
final class BaseOnlyConsumer {
    private BaseOnlyConsumer() {}

    static String use() {
        String hash = Sha256.INSTANCE.hex(new byte[] {1, 2, 3});
        String plural = LanguageRules.INSTANCE.pluralCategory("hi", 2);
        boolean dark = ThemeMode.DARK.isDark(false);
        return hash + plural + dark;
    }
}
