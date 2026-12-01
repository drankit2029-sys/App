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

/** Roborazzi captures at the closed width of the 1:1 foldable (432 dp). */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w432dp-h768dp-normal-notround-any-390dpi-keyshidden-nonav")
public class Fold11ClosedSweep {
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
                "roborazzi-sweep/fold11_closed/library/01_library.png");
    }

    @Test
    public void studio01() {
        Activity a = activity();
        show(a, R.layout.fragment_studio);
        RoborazziCapture.capture(a.findViewById(android.R.id.content),
                "roborazzi-sweep/fold11_closed/studio/01_main.png");
    }
}
