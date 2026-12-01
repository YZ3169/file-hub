package com.yuzhuo.filehub.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DesktopRagSecretInitializerTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("桌面版未配置密钥时自动生成并持久化，重启后复用同一密钥")
    void generatesAndReloadsDesktopSecret() throws Exception {
        RagProperties props1 = new RagProperties();
        props1.setEnabled(true);
        DesktopRagSecretInitializer init1 = new DesktopRagSecretInitializer(props1);
        ReflectionTestUtils.setField(init1, "desktop", true);
        ReflectionTestUtils.setField(init1, "dataDir", tempDir.toString());

        init1.init();

        String generated = props1.getInternalSecret();
        assertFalse(generated == null || generated.isBlank());
        Path secretFile = tempDir.resolve("rag-internal.secret");
        assertTrue(Files.isRegularFile(secretFile));
        assertEquals(generated, Files.readString(secretFile, StandardCharsets.UTF_8).trim());

        RagProperties props2 = new RagProperties();
        props2.setEnabled(true);
        DesktopRagSecretInitializer init2 = new DesktopRagSecretInitializer(props2);
        ReflectionTestUtils.setField(init2, "desktop", true);
        ReflectionTestUtils.setField(init2, "dataDir", tempDir.toString());
        init2.init();

        assertEquals(generated, props2.getInternalSecret());
    }

    @Test
    @DisplayName("桌面版配置或密钥文件含公开占位口令时自动忽略并重新生成强密钥")
    void ignoresConfiguredPlaceholderSecretAndRegeneratesPlaceholderFile() throws Exception {
        RagProperties props = new RagProperties();
        props.setEnabled(true);
        props.setInternalSecret("CHANGE-ME-LOCAL-SECRET");
        DesktopRagSecretInitializer initializer = new DesktopRagSecretInitializer(props);
        ReflectionTestUtils.setField(initializer, "desktop", true);
        ReflectionTestUtils.setField(initializer, "dataDir", tempDir.toString());

        initializer.init();

        assertNotEquals("CHANGE-ME-LOCAL-SECRET", props.getInternalSecret());
        assertTrue(RagProperties.isValidInternalSecret(props.getInternalSecret()));

        Path badDir = tempDir.resolve("bad-secret-file");
        Files.createDirectories(badDir);
        Path badSecretFile = badDir.resolve("rag-internal.secret");
        Files.writeString(badSecretFile, "change-me-local-secret", StandardCharsets.UTF_8);

        RagProperties badProps = new RagProperties();
        badProps.setEnabled(true);
        DesktopRagSecretInitializer badInit = new DesktopRagSecretInitializer(badProps);
        ReflectionTestUtils.setField(badInit, "desktop", true);
        ReflectionTestUtils.setField(badInit, "dataDir", badDir.toString());

        badInit.init();

        assertNotEquals("change-me-local-secret", badProps.getInternalSecret());
        assertTrue(RagProperties.isValidInternalSecret(badProps.getInternalSecret()));
        String diskSecret = Files.readString(badSecretFile, StandardCharsets.UTF_8).trim();
        assertEquals(badProps.getInternalSecret(), diskSecret);
    }
}
