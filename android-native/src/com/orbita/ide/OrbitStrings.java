package com.orbita.ide;

import android.content.Context;
import android.content.res.Resources;

final class OrbitStrings {
    private static volatile Resources resources;

    private OrbitStrings() {}

    static void initialize(Context context) {
        resources = context.getApplicationContext().getResources();
    }

    static String localized(int id) {
        return resources.getString(id);
    }
}
