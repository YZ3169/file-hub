package com.yuzhuo.filehub.rag;

import com.yuzhuo.filehub.auth.OpaqueToken;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * 桌面版 RAG 内部共享密钥自动对齐：若未显式配置 {@code FILE_HUB_RAG_INTERNAL_SECRET}，
 * 则在桌面数据目录自动生成并持久化 {@code rag-internal.secret}，供桌面伴生脚本自动读取。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DesktopRagSecretInitializer {

    private final RagProperties properties;

    @Value("${file-hub.desktop:false}")
    private boolean desktop;

    @Value("${filehub.data.dir:${user.home}/FileHub}")
    private String dataDir;

    @PostConstruct
    public void init() {
        if (!desktop || !properties.isEnabled()) {
            return;
        }
        String current = properties.getInternalSecret();
        if (RagProperties.isValidInternalSecret(current)) {
            return;
        }
        if (current != null && !current.isBlank()) {
            log.warn("检测到桌面版 RAG 内部通信密钥为无效占位口令，将忽略并改用自动生成的本地密钥");
            properties.setInternalSecret("");
        }
        Path secretFile = Paths.get(dataDir).toAbsolutePath().normalize().resolve("rag-internal.secret");
        if (Files.isSymbolicLink(secretFile)) {
            throw new IllegalStateException("拒绝使用符号链接作为 RAG 内部通信密钥文件：" + secretFile);
        }
        try {
            if (tryLoadExisting(secretFile)) {
                return;
            }
            String generated = OpaqueToken.generate();
            Files.createDirectories(secretFile.getParent());
            try {
                writeNewSecretFile(secretFile, generated);
            } catch (FileAlreadyExistsException e) {
                if (Files.isSymbolicLink(secretFile)) {
                    throw new IllegalStateException("拒绝使用符号链接作为 RAG 内部通信密钥文件：" + secretFile, e);
                }
                if (tryLoadExisting(secretFile)) {
                    return;
                }
                throw e;
            }
            properties.setInternalSecret(generated);
            log.info("已为桌面版自动生成 RAG 内部通信密钥：{}", secretFile);
        } catch (UnsupportedOperationException | IOException e) {
            log.warn("初始化桌面版 RAG 内部通信密钥失败：{}", secretFile, e);
        }
    }

    private boolean tryLoadExisting(Path secretFile) throws IOException {
        if (!Files.isRegularFile(secretFile, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        String existing = Files.readString(secretFile, StandardCharsets.UTF_8).trim();
        if (RagProperties.isValidInternalSecret(existing)) {
            properties.setInternalSecret(existing);
            log.info("已从桌面数据目录加载 RAG 内部通信密钥：{}", secretFile);
            return true;
        }
        if (!existing.isEmpty()) {
            log.warn("桌面 RAG 内部通信密钥文件包含无效占位口令，将重新生成并覆盖：{}", secretFile);
            if (Files.isSymbolicLink(secretFile)) {
                throw new IllegalStateException("拒绝使用符号链接作为 RAG 内部通信密钥文件：" + secretFile);
            }
            Files.deleteIfExists(secretFile);
        }
        return false;
    }

    private void writeNewSecretFile(Path secretFile, String secret) throws IOException {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
        if (views.contains("posix")) {
            try (FileChannel ch = FileChannel.open(
                    secretFile,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                writeFully(ch, bytes);
            }
            return;
        }
        try (FileChannel ch = FileChannel.open(
                secretFile,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            writeFully(ch, bytes);
        }
        if (views.contains("acl")) {
            tightenWindowsAcl(secretFile);
        }
    }

    private static void writeFully(FileChannel ch, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            ch.write(buf);
        }
    }

    private void tightenWindowsAcl(Path secretFile) {
        try {
            AclFileAttributeView aclView = Files.getFileAttributeView(secretFile, AclFileAttributeView.class);
            if (aclView == null) {
                return;
            }
            UserPrincipal owner = aclView.getOwner();
            if (owner == null) {
                return;
            }
            Set<AclEntryPermission> fullAccess = EnumSet.allOf(AclEntryPermission.class);
            List<AclEntry> entries = new ArrayList<>();
            entries.add(AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(fullAccess)
                    .build());
            UserPrincipalLookupService lookup = secretFile.getFileSystem().getUserPrincipalLookupService();
            for (String builtin : List.of("BUILTIN\\Administrators", "NT AUTHORITY\\SYSTEM")) {
                try {
                    UserPrincipal principal = lookup.lookupPrincipalByName(builtin);
                    if (!principal.equals(owner)) {
                        entries.add(AclEntry.newBuilder()
                                .setType(AclEntryType.ALLOW)
                                .setPrincipal(principal)
                                .setPermissions(fullAccess)
                                .build());
                    }
                } catch (IOException ignored) {
                    // 本地化系统名称不同或不可解析时跳过
                }
            }
            aclView.setAcl(entries);
        } catch (Exception e) {
            log.warn("收紧桌面版 RAG 密钥文件 ACL 失败，已降级继续启动：{}", secretFile, e);
        }
    }
}
