package com.example.kite_connect_test.util;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class StrategyUtil {
    public static String getTimestamp() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
}
