/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.server.spoof;

import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Bounded, canonical configuration shared by the server and its tests. */
final class AttestationConfig {
    static final int CONFIG_LIMIT = 64 * 1024;
    static final int KEYBOX_LIMIT = 256 * 1024;
    private static final Pattern PACKAGE = Pattern.compile(
            "[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+");
    private static final Set<String> PIF_SHARED_SIBLINGS = Set.of(
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.gsf.login",
            "com.google.android.backuptransport",
            "com.android.vending");
    static final String DEFAULT_TS_TARGETS = String.join("\n",
            "com.android.vending",
            "com.google.android.gsf",
            "com.google.android.gms",
            "com.google.android.contactkeys",
            "com.google.android.ims",
            "com.google.android.safetycore",
            "com.google.android.apps.walletnfcrel",
            "com.google.android.apps.nbu.paisa.user",
            "com.revolut.revolut!",
            "io.github.qwq233.keyattestation?",
            "io.github.vvb2060.keyattestation?",
            "io.github.vvb2060.mahoshojo?",
            "icu.nullptr.nativetest?",
            "com.reveny.nativecheck?",
            "com.zhenxi.hunter?",
            "com.android.nativetest?",
            "io.liankong.riskdetector?",
            "luna.safe.luna?",
            "com.eltavine.duckdetector?",
            "com.rem01gaming.disclosure?",
            "wu.keyChain.test?",
            "com.kikyps.crackme?",
            "com.chunqiunativecheck?") + "\n";

    private AttestationConfig() {}

    static void checkSize(String text, int max) {
        if (text == null || text.length() > max
                || text.getBytes(StandardCharsets.UTF_8).length > max) {
            throw new IllegalArgumentException("Configuration is missing or too large");
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) {
                    throw new IllegalArgumentException("Invalid Unicode input");
                }
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("Invalid Unicode input");
            }
        }
    }

    static String pif(String text) {
        checkSize(text, CONFIG_LIMIT);
        if (text.trim().isEmpty()) return "";
        StringWriter result = new StringWriter();
        Set<String> keys = new HashSet<>();
        try (JsonReader reader = new JsonReader(new StringReader(text));
                JsonWriter writer = new JsonWriter(result)) {
            reader.setLenient(false);
            reader.beginObject();
            writer.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (keys.size() >= 256 || key.isEmpty() || key.length() > 128
                        || !keys.add(key)) {
                    throw new IllegalArgumentException("Too many, empty, or duplicate PIF fields");
                }
                writer.name(key);
                JsonToken token = reader.peek();
                if (token == JsonToken.STRING) {
                    String value = reader.nextString();
                    checkSize(value, 4096);
                    writer.value(value);
                } else if (token == JsonToken.BOOLEAN) {
                    writer.value(reader.nextBoolean());
                } else if (token == JsonToken.NUMBER) {
                    // Profiles commonly encode SDK and patch values as JSON numbers.
                    String value = reader.nextString();
                    if (!value.matches("-?[0-9]{1,10}")) {
                        throw new IllegalArgumentException("PIF numeric fields must be integers");
                    }
                    writer.value(value);
                } else {
                    throw new IllegalArgumentException("PIF fields must be flat scalar values");
                }
                checkSize(key, 128);
            }
            reader.endObject();
            writer.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT || keys.isEmpty()) {
                throw new IllegalArgumentException("PIF object is empty or has trailing input");
            }
            writer.flush();
            String normalized = result.toString();
            checkSize(normalized, CONFIG_LIMIT);
            return normalized;
        } catch (IOException | IllegalStateException e) {
            throw new IllegalArgumentException("Invalid PIF JSON");
        }
    }

    static Map<String, Character> targets(String text) {
        checkSize(text, CONFIG_LIMIT);
        Map<String, Character> result = new LinkedHashMap<>();
        for (String raw : text.split("\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            char suffix = line.charAt(line.length() - 1);
            char mode = suffix == '?' || suffix == '!' || suffix == '-' ? suffix : ' ';
            String pkg = mode == ' ' ? line : line.substring(0, line.length() - 1).trim();
            if (!PACKAGE.matcher(pkg).matches() || result.containsKey(pkg)
                    || result.size() >= 512) {
                throw new IllegalArgumentException("Invalid, duplicate, or excessive target entries");
            }
            result.put(pkg, mode);
        }
        return result;
    }

    static String targetText(Map<String, Character> targets) {
        StringBuilder out = new StringBuilder();
        targets.forEach((pkg, mode) -> out.append(pkg)
                .append(mode == ' ' ? "" : String.valueOf(mode)).append('\n'));
        return out.toString();
    }

    static String patch(String value) {
        checkSize(value, 128);
        value = value.trim();
        if (value.isEmpty()) return "";
        try {
            LocalDate date = LocalDate.parse(value);
            if (date.getYear() < 2000 || date.getYear() > 2100
                    || !date.toString().equals(value)) {
                throw new IllegalArgumentException("Patch must be an ISO date");
            }
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Patch must use YYYY-MM-DD");
        }
        return value;
    }

    static boolean allowsPif(String[] packages) {
        if (packages == null || packages.length == 0) return false;
        boolean hasPrimary = false;
        for (String pkg : packages) {
            if (pkg == null || !PIF_SHARED_SIBLINGS.contains(pkg)) {
                return false;
            }
            if ("com.google.android.gms".equals(pkg) || "com.android.vending".equals(pkg)) {
                hasPrimary = true;
            }
        }
        return hasPrimary;
    }

    static boolean allows(Map<String, Character> targets, String[] packages) {
        if (packages == null || packages.length == 0) return false;
        // Allow a UID if at least one package is targeted and none is explicitly skipped.
        boolean matched = false;
        for (String pkg : packages) {
            Character mode = targets.get(pkg);
            if (mode != null && mode == '-') return false;
            if (mode != null) matched = true;
        }
        return matched;
    }
}
