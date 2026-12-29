package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApplyAtsTest {
    @Test void formUrls() {
        ObjectNode ashby = Json.obj().put("ats_type", "ashby").put("apply_url", "https://a/b/1?utm=x");
        ObjectNode lever = Json.obj().put("ats_type", "lever").put("apply_url", "https://a/b/1/apply");
        ObjectNode greenhouse = Json.obj().put("ats_type", "greenhouse").put("apply_url", "https://a?gh_jid=1");
        assertEquals("https://a/b/1/application", ApplyAts.formUrl(ashby));
        assertEquals("https://a/b/1/apply", ApplyAts.formUrl(lever));
        assertEquals("https://a?gh_jid=1", ApplyAts.formUrl(greenhouse));
    }

    @Test void browserSandboxIsOnUnlessDisabled(@TempDir Path root) throws Exception {
        assertTrue(ApplyAts.launchOptions(true).chromiumSandbox);
        Files.writeString(root.resolve(".env"), "CHROMIUM_SANDBOX=false\n");
        try {
            Env.load(root);
            assertFalse(ApplyAts.launchOptions(true).chromiumSandbox);
        } finally { Env.load(root.resolve("missing")); }
    }
}
