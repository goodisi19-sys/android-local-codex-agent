package io.localcodex.agent.fixture;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Test-only external activity. Java avoids relying on the target app's Kotlin runtime in a separate process. */
public class AccessibilityFixtureActivity extends Activity {
    private Button button;
    private TextView count;
    private int clicks;
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        button = new Button(this);
        button.setAllCaps(false); // Exact fixture labels; Material otherwise exposes uppercase text to accessibility.
        button.setText("Details");
        button.setOnClickListener(v -> {
            clicks++;
            count.setText("Fixture taps: " + clicks);
        });
        count = new TextView(this);
        count.setText("Fixture taps: " + clicks);
        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.addView(button);
        stack.addView(count);
        setContentView(stack);
        applyMode(getIntent());
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyMode(intent);
    }
    private void applyMode(Intent intent) {
        String mode = intent.getStringExtra("mode");
        if ("reset".equals(mode)) {
            clicks = 0;
            button.setText("Details");
            count.setText("Fixture taps: 0");
        } else if ("changed".equals(mode)) {
            button.setText("Overview");
        } else if ("sensitive".equals(mode)) {
            button.setText("Enter password");
        } else if ("navhide".equals(mode)) {
            // Ordinary app UI transition; does not change accessibility permissions.
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        } else if ("navshow".equals(mode)) {
            getWindow().getDecorView().setSystemUiVisibility(0);
        }
    }
}
