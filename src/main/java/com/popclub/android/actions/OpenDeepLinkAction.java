package com.popclub.android.actions;

import com.popclub.android.driver.DriverManager;
import com.popclub.model.Step;
import io.appium.java_client.AppiumDriver;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Opens a deep link / URL in the app under test via adb shell am start.
 *
 * YAML usage:
 *   - action: openDeepLink
 *     value: "https://dl.popclub.co/qa-testing"
 */
public class OpenDeepLinkAction implements Action {

    private static final String APP_PACKAGE = "com.popclub.android";

    @Override
    public void perform(Step step) {
        String url = step.value;
        if (url == null || url.isBlank()) {
            throw new RuntimeException("openDeepLink requires a 'value' field with the URL");
        }

        AppiumDriver driver = DriverManager.getDriver();

        // Use adb shell am start with VIEW intent to open URL in the app
        Map<String, Object> args = new HashMap<>();
        args.put("command", "am");
        args.put("args", Arrays.asList(
                "start", "-a", "android.intent.action.VIEW",
                "-d", url,
                "-p", APP_PACKAGE
        ));
        driver.executeScript("mobile: shell", args);

        System.out.println("[openDeepLink] Opened via adb am start: " + url);

        // Give the app time to handle the deep link
        try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
    }
}
