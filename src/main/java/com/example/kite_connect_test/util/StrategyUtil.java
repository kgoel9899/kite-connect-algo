package com.example.kite_connect_test.util;

import java.nio.ByteBuffer;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.UUID;

public class StrategyUtil {
    public static String getTimestamp() {
        return ZonedDateTime.now(ZoneId.of("Asia/Kolkata"))
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
    public static boolean isDevEnv(String activeProfile) {
        return activeProfile.equals("dev");
    }
    public static String generateShortUuid() {
        UUID uuid = UUID.randomUUID();
        byte[] uuidBytes = asByteArray(uuid);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(uuidBytes); // 22 chars
    }

    private static byte[] asByteArray(UUID uuid) {
        byte[] bytes = new byte[16];
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        bb.putLong(uuid.getMostSignificantBits());
        bb.putLong(uuid.getLeastSignificantBits());
        return bytes;
    }
}
