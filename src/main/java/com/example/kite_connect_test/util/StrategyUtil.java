package com.example.kite_connect_test.util;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

public class StrategyUtil {
    public static String getTimestamp() {
        return ZonedDateTime.now(ZoneId.of("Asia/Kolkata"))
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
    public static boolean isDevEnv(String activeProfile) {
        return activeProfile.equals("dev");
    }
}
