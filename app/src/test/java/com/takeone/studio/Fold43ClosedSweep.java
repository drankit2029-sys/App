package com.takeone.studio;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** Roborazzi captures at the closed width of the 4:3 foldable (480 dp). */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w480dp-h768dp-normal-notround-any-420dpi-keyshidden-nonav")
public class Fold43ClosedSweep {
    private Activity activity() {
        return Robolectric.buildActivity(Activity.class).setup().get();
    }

    private void show(Activity a, int layout) {
        View root = LayoutInflater.from(a)
                .inflate(layout, a.findViewById(android.R.id.content), false);
        a.setContentView(root);
    }

    @Test
    public void library01() {
        Activity a = activity();
        show(a, R.layout.fragment_library);
        RoborazziCapture.capture(a.findViewById(android.R.id.content),
                "roborazzi-sweep/fold43_closed/library/01_library.png");
    }

    @Test
    public void studio01() {
        Activity a = activity();
        show(a, R.layout.fragment_studio);
        RoborazziCapture.capture(a.findViewById(android.R.id.content),
                "roborazzi-sweep/fold43_closed/studio/01_main.png");
    }
}
