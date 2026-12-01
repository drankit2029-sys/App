package com.takeone.studio;

import android.view.View;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Emulator-free screenshot capture via Robolectric Native Graphics + Roborazzi. */
final class RoborazziCapture {
    private RoborazziCapture() {}

    static void capture(View view, String path) {
        try {
            Class<?> optsCls = Class.forName("com.github.takahirom.roborazzi.RoborazziOptions");
            Class<?> capCls = Class.forName("com.github.takahirom.roborazzi.RoborazziOptions$CaptureType");
            Class<?> repCls = Class.forName("com.github.takahirom.roborazzi.RoborazziOptions$ReportOptions");
            Class<?> cmpCls = Class.forName("com.github.takahirom.roborazzi.RoborazziOptions$CompareOptions");
            Class<?> recCls = Class.forName("com.github.takahirom.roborazzi.RoborazziOptions$RecordOptions");
            Class<?> shotCls = Class.forName("com.github.takahirom.roborazzi.RoborazziOptions$CaptureType$Screenshot");
            Object cap = shotCls.getConstructor().newInstance();
            Object opts = optsCls.getConstructor(capCls, repCls, cmpCls, recCls)
                    .newInstance(cap, repCls.getConstructor().newInstance(),
                            cmpCls.getConstructor().newInstance(),
                            recCls.getConstructor().newInstance());

            Class<?> kt = Class.forName("com.github.takahirom.roborazzi.RoborazziKt");
            MethodHandle mh = MethodHandles.lookup().findStatic(kt, "captureRoboImage",
                    MethodType.methodType(void.class, View.class, String.class, optsCls));
            mh.invoke(view, path, opts);
        } catch (Throwable e) {
            throw new RuntimeException("Roborazzi capture failed for " + path, e);
        }
    }
}
