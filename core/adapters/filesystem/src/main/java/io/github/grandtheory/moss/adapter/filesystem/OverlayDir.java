package io.github.grandtheory.moss.adapter.filesystem;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 以目录句柄操作用户 overlay 内的文件。
 *
 * <p>overlay 位于 Principal 可写目录下；portal 带 {@code CAP_DAC_OVERRIDE}，
 * 按路径打开可能被 Principal 抢换成符号链接而读到或写到别处。这里从
 * {@code principalRoot} 起用 {@link SecureDirectoryStream} 逐级
 * {@code NOFOLLOW} 打开 {@code .dsh-home/profiles/<name>}，之后所有读写都
 * 相对于已打开的目录句柄；读文件用 {@code O_NOFOLLOW} 并限制大小。
 */
final class OverlayDir implements AutoCloseable {

    static final int MAX_PATCH_BYTES = 4 * 1024 * 1024;

    enum Kind {
        MISSING, REGULAR, SYMLINK, OTHER
    }

    private final Path path;
    private final List<AutoCloseable> opened = new ArrayList<>();
    private final SecureDirectoryStream<Path> secure;

    private OverlayDir(Path path, SecureDirectoryStream<Path> secure) {
        this.path = path;
        this.secure = secure;
    }

    static OverlayDir open(Path principalRoot, String profileName) throws IOException {
        Path profiles = principalRoot.resolve(".dsh-home").resolve("profiles");
        Path overlay = profiles.resolve(profileName);
        DirectoryStream<Path> rootStream = Files.newDirectoryStream(principalRoot);
        if (!(rootStream instanceof SecureDirectoryStream<Path> rootSecure)) {
            rootStream.close();
            throw new IllegalStateException(
                    "profile overlay 需要支持 SecureDirectoryStream 的文件系统: " + principalRoot);
        }
        List<AutoCloseable> opened = new ArrayList<>();
        opened.add(rootStream);
        try {
            SecureDirectoryStream<Path> homeSecure = openSubdir(rootSecure, ".dsh-home");
            opened.add(homeSecure);
            SecureDirectoryStream<Path> profilesSecure = openSubdir(homeSecure, "profiles");
            opened.add(profilesSecure);
            SecureDirectoryStream<Path> overlaySecure = openSubdir(profilesSecure, profileName);
            opened.add(overlaySecure);
            OverlayDir dir = new OverlayDir(overlay, overlaySecure);
            dir.opened.addAll(opened);
            return dir;
        } catch (IOException | RuntimeException failure) {
            closeAll(opened);
            throw failure;
        }
    }

    private static SecureDirectoryStream<Path> openSubdir(
            SecureDirectoryStream<Path> parent, String name) throws IOException {
        Path child = Path.of(name);
        BasicFileAttributes attrs = parent.getFileAttributeView(
                        child, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .readAttributes();
        if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
            throw new IllegalStateException(
                    "profile overlay 路径不是真实目录: " + child
                            + "；删除该 overlay 目录后由 provision 重建");
        }
        return parent.newDirectoryStream(child, LinkOption.NOFOLLOW_LINKS);
    }

    Kind kind(String name) throws IOException {
        try {
            BasicFileAttributes attrs = secure.getFileAttributeView(
                            Path.of(name), BasicFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS)
                    .readAttributes();
            return classify(attrs);
        } catch (NoSuchFileException missing) {
            return Kind.MISSING;
        }
    }

    private static Kind classify(BasicFileAttributes attrs) {
        if (attrs.isSymbolicLink()) {
            return Kind.SYMLINK;
        }
        if (attrs.isRegularFile()) {
            return Kind.REGULAR;
        }
        return Kind.OTHER;
    }

    String readRegular(String name, int maxBytes) throws IOException {
        if (kind(name) != Kind.REGULAR) {
            throw new IllegalStateException(
                    "profile 的 " + name + " 不是普通文件: " + path.resolve(name)
                            + "；删除该 overlay 目录后由 provision 重建");
        }
        try (SeekableByteChannel channel = secure.newByteChannel(Path.of(name),
                Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            return readBounded(channel, maxBytes, path.resolve(name));
        }
    }

    private static String readBounded(
            SeekableByteChannel channel, int maxBytes, Path file) throws IOException {
        long size = channel.size();
        if (size > maxBytes) {
            throw new IllegalStateException(
                    "profile patch 文件过大（" + size + " 字节）: " + file);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(size, 0));
        ByteBuffer buffer = ByteBuffer.allocate(8192);
        int total = 0;
        while (true) {
            buffer.clear();
            int read = channel.read(buffer);
            if (read < 0) {
                break;
            }
            total += read;
            if (total > maxBytes) {
                throw new IllegalStateException("profile patch 文件过大: " + file);
            }
            out.write(buffer.array(), 0, read);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out.toByteArray()))
                    .toString();
        } catch (CharacterCodingException failure) {
            throw new IllegalStateException("profile patch 文件不是合法 UTF-8: " + file, failure);
        }
    }

    boolean hasPermissions(String name, Set<PosixFilePermission> expected) throws IOException {
        try {
            PosixFileAttributes attrs = secure.getFileAttributeView(
                            Path.of(name), PosixFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS)
                    .readAttributes();
            return attrs.isRegularFile() && attrs.permissions().equals(expected);
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    void writeAtomic(String name, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Path temp = Path.of(".cordis-patch-" + UUID.randomUUID() + ".tmp");
        boolean moved = false;
        try {
            try (SeekableByteChannel channel = secure.newByteChannel(temp,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(
                            "rw-------")))) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                secure.move(temp, secure, Path.of(name));
                moved = true;
            }
        } finally {
            if (!moved) {
                try {
                    secure.deleteFile(temp);
                } catch (IOException ignored) {
                    // 清理失败不能覆盖原始异常
                }
            }
        }
    }

    @Override
    public void close() throws IOException {
        closeAll(opened);
    }

    private static void closeAll(List<AutoCloseable> closeables) {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            try {
                closeables.get(i).close();
            } catch (Exception ignored) {
                // 关闭失败不影响主流程
            }
        }
    }
}
