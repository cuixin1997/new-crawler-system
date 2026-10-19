package com.crawler.executor;

import java.util.Random;
import org.json.JSONObject;

public final class UiCommandSupportRegression {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void rejected(String query) {
        try { UiCommandSupport.selector(query); throw new AssertionError("Invalid selector accepted: " + query); }
        catch (IllegalArgumentException expected) { }
    }
    public static void main(String[] args) throws Exception {
        JSONObject node = new JSONObject().put("text", "Hello world").put("id", "app:id/input")
            .put("desc", "Input field").put("class_name", "android.widget.EditText")
            .put("editable", true).put("enabled", true).put("visible", true)
            .put("selected", false).put("clickable", true);
        check(UiCommandSupport.matches(UiCommandSupport.selector("{\"text_contains\":\"world\",\"editable\":true,\"enabled\":true}"), node), "AND match");
        check(!UiCommandSupport.matches(UiCommandSupport.selector("{\"text_contains\":\"world\",\"editable\":false}"), node), "AND must reject nonmatch");
        check(!UiCommandSupport.matches(UiCommandSupport.selector("{\"text\":\"world\"}"), node), "exact text must stay exact");
        check(UiCommandSupport.matches(UiCommandSupport.selector("{\"id\":\"app:id/input\",\"desc_contains\":\"field\",\"class_name\":\"android.widget.EditText\",\"selected\":false,\"clickable\":true,\"visible\":true}"), node), "all selector fields");
        rejected("{\"text_contians\":\"Hello\"}");
        rejected("{\"editable\":\"true\"}");
        rejected("{\"id\":null}");
        rejected("[]");
        rejected("{\"index\":0}");
        UiCommandSupport.Bounds screen = new UiCommandSupport.Bounds(0, 0, 1080, 2400);
        UiCommandSupport.Bounds item = new UiCommandSupport.Bounds(-5, 2398, 4, 2410).intersect(screen);
        check(item.valid() && item.left == 0 && item.bottom == 2400, "clip partially visible node");
        Random random = new Random(117);
        UiCommandSupport.Point fixed = UiCommandSupport.point(100, 200, 0, screen, random);
        check(fixed.x == 100 && fixed.y == 200, "zero radius must be exact");
        boolean varied = false;
        for (int i = 0; i < 20000; i++) {
            UiCommandSupport.Point point = UiCommandSupport.point(2, 2399, 64, item, random);
            check(point.x >= 0 && point.x < 4 && point.y >= 2398 && point.y < 2400, "tiny clipped node must contain touch");
            UiCommandSupport.Point free = UiCommandSupport.point(500, 800, 3, screen, random);
            int dx = free.x - 500, dy = free.y - 800;
            check(dx * dx + dy * dy <= 9, "jitter must stay inside chosen pixel radius");
            varied |= dx != 0 || dy != 0;
        }
        check(varied, "jitter should vary coordinates");
        UiCommandSupport.Point clipped = UiCommandSupport.point(Integer.MIN_VALUE, Integer.MAX_VALUE, 0, screen, random);
        check(clipped.x == 0 && clipped.y == 2399, "coordinates clipped without integer overflow");
        try { UiCommandSupport.point(0, 0, -1, screen, random); throw new AssertionError("negative jitter"); }
        catch (IllegalArgumentException expected) { }
        try { UiCommandSupport.point(0, 0, 65, screen, random); throw new AssertionError("unbounded jitter"); }
        catch (IllegalArgumentException expected) { }
        try { UiCommandSupport.point(0, 0, 0, new UiCommandSupport.Bounds(0, 0, 0, 0), random); throw new AssertionError("empty bounds"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("PASS: production UI selector AND/type checks and 20000 clipped pixel-jitter cases");
    }
}
