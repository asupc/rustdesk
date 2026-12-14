package com.uurustdesk;

import android.content.Context;
import android.content.res.Configuration;

final class HomeTheme {
    private HomeTheme() {}

    static boolean isDark(Context context) {
        return (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }
}
