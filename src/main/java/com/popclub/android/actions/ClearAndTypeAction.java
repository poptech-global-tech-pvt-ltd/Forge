package com.popclub.android.actions;

import com.popclub.android.driver.DriverManager;
import com.popclub.core.TestContext;
import com.popclub.driver.ForgeDriverContext;
import com.popclub.model.Step;
import io.appium.java_client.AppiumBy;
import io.appium.java_client.AppiumDriver;
import org.openqa.selenium.WebElement;

import java.util.Map;

/**
 * clearAndType — clears and types into whatever field is already focused, without tapping
 * first. Use after an explicit {@code tap} when re-focusing the field would be unsafe (e.g. it
 * re-triggers an autofill dialog). For the common tap-then-type case, use {@code enterText}.
 */
public class ClearAndTypeAction implements Action {

    @Override
    public void perform(Step step) {
        String text = step.value != null ? step.value
                : (step.variable != null ? TestContext.getScalarData(step.variable) : "");

        if (ForgeDriverContext.isActive()) {
            ForgeDriverContext.get().clearAndType(text);
            return;
        }

        AppiumDriver driver = DriverManager.getDriver();
        try {
            WebElement editText = driver.findElement(
                    AppiumBy.xpath("//android.widget.EditText[@focused='true']"));
            editText.clear();
            editText.sendKeys(text);
        } catch (Exception ex) {
            driver.executeScript("mobile: type", Map.of("text", text));
        }
    }
}
