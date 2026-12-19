package dev.fabriclinuxvm;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/** FoxBook falls back to English for Minecraft languages without a translation. */
public final class FoxBookText {
    private static final Properties ENGLISH = loadEnglish();
    private static volatile boolean russian;

    private FoxBookText() {}

    public static void language(String selected) { russian = "ru_ru".equals(selected); }

    public static String tr(String russianText) {
        return russian ? russianText : ENGLISH.getProperty(russianText, russianText);
    }

    public static String tr(String russianText, String englishText) {
        return russian ? russianText : englishText;
    }

    private static Properties loadEnglish() {
        Properties result = new Properties();
        try (var input = FoxBookText.class.getResourceAsStream("/assets/fabric-linux-vm/en_us.properties")) {
            if (input != null) result.load(new InputStreamReader(input, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
        return result;
    }
}
