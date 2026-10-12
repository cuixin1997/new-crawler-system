package framework;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 返回字段说明（对应 PhalApi 注释里的 @return）。
 * 格式：分号分隔的「字段 说明」，如 @ReturnNote("title 欢迎语; time 时间戳")
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ReturnNote {
    String value();
}
