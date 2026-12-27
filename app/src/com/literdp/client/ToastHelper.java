package com.literdp.client;

import android.content.Context;
import android.widget.Toast;

public final class ToastHelper {
    private ToastHelper() {}

    public static void show(Context c, int resId) {
        Toast.makeText(c, resId, Toast.LENGTH_SHORT).show();
    }

    public static void show(Context c, String text) {
        Toast.makeText(c, text, Toast.LENGTH_SHORT).show();
    }
}
