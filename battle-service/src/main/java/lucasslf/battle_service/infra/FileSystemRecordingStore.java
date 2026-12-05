package lucasslf.battle_service.infra;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.stream.Stream;

/**
 * Recordings as gzipped JSONL files under a directory
 * ({@code RECORDING_FS_DIR}): {@code recordings/<battleId>.jsonl.gz}
 * and {@code quarantine/<battleId>.jsonl.gz}. Dev/smoke store — in
 * compose the runner and API roles share one volume, so a recording
 * the runner writes is immediately replayable through the API.
 */
public class FileSystemRecordingStore extends GzippedRecordingStore {

    private final Path root;

    public FileSystemRecordingStore(Path root) {
        this.root = root;
    }

    @Override
    public String name() {
        return "fs";
    }

    Path root() {
        return root;
    }

    private Path pathFor(String key) {
        // Keys are built from battle UUIDs only; resolve under root.
        return root.resolve(key);
    }

    @Override
    protected void putObject(String key, Path gzippedFile)
            throws IOException {
        Path target = pathFor(key);
        Files.createDirectories(target.getParent());
        // #85 + #103: sandbox UIDs must not read other battles'
        // recordings, but the non-root API role (battleapi, uid
        // outside the sandbox lease pool) reads and retention-
        // prunes the shared fs volume. Group-share with battleapi
        // only (2770); without that group (dev), owner-only.
        shareDirectory(root);
        shareDirectory(target.getParent());
        // Write-then-rename in the same directory: a concurrent
        // replay never sees a half-written recording.
        Path temp = Files.createTempFile(
                target.getParent(), ".recording-", ".tmp");
        try {
            Files.copy(gzippedFile, temp,
                    StandardCopyOption.REPLACE_EXISTING);
            shareFile(temp);
            try {
                Files.move(temp, target,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        shareFile(target);
    }

    private static void shareDirectory(Path dir) {
        try {
            if (setBattleApiGroup(dir)) {
                Files.setPosixFilePermissions(dir, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                        PosixFilePermission.GROUP_READ,
                        PosixFilePermission.GROUP_WRITE,
                        PosixFilePermission.GROUP_EXECUTE));
                try {
                    // setgid: new recordings inherit battleapi.
                    Files.setAttribute(dir, "unix:mode", 02770);
                } catch (Exception ignored) {
                    // Group already set explicitly per file.
                }
            } else {
                Files.setPosixFilePermissions(dir, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE));
            }
        } catch (Exception ignored) {
            // Non-POSIX filesystem (dev).
        }
    }

    private static void shareFile(Path file) {
        try {
            EnumSet<PosixFilePermission> permissions = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE);
            if (setBattleApiGroup(file)) {
                permissions.add(PosixFilePermission.GROUP_READ);
            }
            Files.setPosixFilePermissions(file, permissions);
        } catch (Exception ignored) {
            // Non-POSIX filesystem (dev).
        }
    }

    private static boolean setBattleApiGroup(Path path) {
        try {
            GroupPrincipal group = path.getFileSystem()
                    .getUserPrincipalLookupService()
                    .lookupPrincipalByGroupName("battleapi");
            Files.getFileAttributeView(path,
                    PosixFileAttributeView.class).setGroup(group);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    protected InputStream getObject(String key) throws IOException {
        Path path = pathFor(key);
        return Files.isRegularFile(path)
                ? Files.newInputStream(path) : null;
    }

    @Override
    protected boolean objectExists(String key) {
        return Files.isRegularFile(pathFor(key));
    }

    @Override
    protected void deleteObject(String key) throws IOException {
        Files.deleteIfExists(pathFor(key));
    }

    @Override
    protected List<RecordingInfo> listObjects(String prefix)
            throws IOException {
        Path dir = root.resolve(prefix);
        List<RecordingInfo> recordings = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return recordings;
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                RecordingInfo info = infoFromKey(
                        prefix + file.getFileName(),
                        Files.getLastModifiedTime(file).toInstant());
                if (info != null) {
                    recordings.add(info);
                }
            }
        }
        return recordings;
    }
}
