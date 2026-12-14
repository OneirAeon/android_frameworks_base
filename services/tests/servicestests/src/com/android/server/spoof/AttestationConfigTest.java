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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Map;

public class AttestationConfigTest {
    @Test
    public void pifNormalizesFlatScalars() {
        assertEquals("{\"MODEL\":\"test\",\"SDK_INT\":\"31\",\"spoofBuild\":true}",
                AttestationConfig.pif(
                        "{\"MODEL\":\"test\",\"SDK_INT\":31,\"spoofBuild\":true}"));
        assertEquals("", AttestationConfig.pif(" \n"));
    }

    @Test
    public void pifRejectsMalformedAndNestedInput() {
        String[] invalid = {"{}", "[]", "{", "{\"a\":null}", "{\"a\":[]}",
                "{\"a\":{}}", "{\"a\":1.5}", "{\"a\":true,\"a\":false}",
                "{\"a\":1} {}", "{a:1}", "{\"a\":1,}", "{\"\":1}"};
        for (String input : invalid) rejects(() -> AttestationConfig.pif(input));
    }

    @Test
    public void enforcesUtf8AndUnicodeBounds() {
        AttestationConfig.checkSize("abcd", 4);
        AttestationConfig.checkSize("\ud83d\ude00", 4);
        rejects(() -> AttestationConfig.checkSize("\ud83d\ude00", 3));
        rejects(() -> AttestationConfig.checkSize("\ud800", 8));
        rejects(() -> AttestationConfig.checkSize("\udc00", 8));
        rejects(() -> AttestationConfig.checkSize(null, 8));
        rejects(() -> AttestationConfig.pif(" ".repeat(AttestationConfig.CONFIG_LIMIT + 1)));
        rejects(() -> AttestationConfig.pif("{\"a\":\"" + "x".repeat(4097) + "\"}"));
        rejects(() -> AttestationConfig.pif("{\"a\":\"\\ud800\"}"));
        StringBuilder many = new StringBuilder("{");
        for (int i = 0; i < 257; i++) {
            if (i > 0) many.append(',');
            many.append('"').append(i).append("\":true");
        }
        many.append('}');
        rejects(() -> AttestationConfig.pif(many.toString()));
    }

    @Test
    public void targetModesRoundTrip() {
        String targets = "org.test.auto\norg.test.leaf?\norg.test.gen!\norg.test.skip-\n";
        Map<String, Character> parsed = AttestationConfig.targets("# comment\n" + targets);
        assertEquals(4, parsed.size());
        assertEquals(targets, AttestationConfig.targetText(parsed));
        assertTrue(AttestationConfig.allows(parsed, new String[]{"org.test.auto"}));
        assertTrue(AttestationConfig.allows(parsed,
                new String[]{"org.test.auto", "org.test.leaf"}));
        assertFalse(AttestationConfig.allows(parsed,
                new String[]{"org.test.auto", "org.test.skip"}));
        assertTrue(AttestationConfig.allows(parsed,
                new String[]{"org.test.auto", "org.test.unlisted"}));
        assertFalse(AttestationConfig.allows(parsed, new String[]{"org.test.unlisted"}));
        assertFalse(AttestationConfig.allows(parsed, new String[0]));
        assertFalse(AttestationConfig.allows(parsed, null));
    }

    @Test
    public void targetsRejectInvalidDuplicateAndExcessiveEntries() {
        rejects(() -> AttestationConfig.targets("org.test.app\norg.test.app-"));
        rejects(() -> AttestationConfig.targets("org.test.app;id"));
        rejects(() -> AttestationConfig.targets("org.test.app??"));
        rejects(() -> AttestationConfig.targets("org.test.1bad"));
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 513; i++) many.append("org.test.app").append(i).append('\n');
        rejects(() -> AttestationConfig.targets(many.toString()));
    }

    @Test
    public void pifRejectsUnlistedSharedUidPackages() {
        assertTrue(AttestationConfig.allowsPif(new String[]{"com.google.android.gms"}));
        assertTrue(AttestationConfig.allowsPif(
                new String[]{"com.google.android.gsf", "com.google.android.gms"}));
        assertTrue(AttestationConfig.allowsPif(new String[]{"com.android.vending"}));
        assertFalse(AttestationConfig.allowsPif(new String[]{"com.google.android.gsf"}));
        assertFalse(AttestationConfig.allowsPif(new String[]{"com.google.android.gms", "org.test"}));
        assertFalse(AttestationConfig.allowsPif(new String[]{"com.google.android.gms.fake"}));
        assertFalse(AttestationConfig.allowsPif(new String[]{null}));
        assertFalse(AttestationConfig.allowsPif(null));
        assertFalse(AttestationConfig.allowsPif(new String[0]));
    }

    @Test
    public void patchRequiresRealIsoDate() {
        assertEquals("", AttestationConfig.patch(""));
        assertEquals("2024-02-29", AttestationConfig.patch(" 2024-02-29 "));
        rejects(() -> AttestationConfig.patch("2025-02-29"));
        rejects(() -> AttestationConfig.patch("2026-13-01"));
        rejects(() -> AttestationConfig.patch("2026-1-01"));
        rejects(() -> AttestationConfig.patch("1999-12-01"));
        rejects(() -> AttestationConfig.patch("YYYY-MM-DD"));
    }

    @Test
    public void migrationDefaultsOffAndPreservesMaterial() throws JSONException {
        JSONObject config = new JSONObject();
        config.put("pif_enabled", true);
        config.put("ts_enabled", true);
        config.put("pif_config", "existing profile");
        config.put("ts_keybox", "existing private material");
        assertTrue(AttestationConfigService.migrateLegacyPi(config));
        assertEquals(Boolean.FALSE, config.get("pif_enabled"));
        assertEquals(Boolean.FALSE, config.get("ts_enabled"));
        assertEquals(1, config.get("legacy_pi_migration_version"));
        assertEquals("existing profile", config.get("pif_config"));
        assertEquals("existing private material", config.get("ts_keybox"));
        config.put("pif_enabled", true);
        config.put("ts_enabled", true);
        assertFalse(AttestationConfigService.migrateLegacyPi(config));
        assertEquals(Boolean.TRUE, config.get("pif_enabled"));
        assertEquals(Boolean.TRUE, config.get("ts_enabled"));

        JSONObject fresh = new JSONObject();
        assertTrue(AttestationConfigService.migrateLegacyPi(fresh));
        assertEquals(Boolean.FALSE, fresh.get("pif_enabled"));
        assertEquals(Boolean.FALSE, fresh.get("ts_enabled"));
        assertFalse(fresh.has("pif_config"));
        assertFalse(fresh.has("ts_keybox"));
    }

    @Test
    public void migrationRejectsUnknownOrMalformedMarker() throws JSONException {
        for (Object version : new Object[]{0, 2, "1", Boolean.TRUE}) {
            JSONObject config = new JSONObject();
            config.put("legacy_pi_migration_version", version);
            config.put("pif_enabled", true);
            try {
                AttestationConfigService.migrateLegacyPi(config);
                fail("Expected unsupported migration version");
            } catch (IllegalStateException expected) {
                assertEquals(Boolean.TRUE, config.get("pif_enabled"));
            }
        }
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
    }
}
