package com.oldmermaidman.gomoku.backend.backup;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The backup directory as the panel sees it (FEATURES.md, «Бэкапы»).
 *
 * <p>The dumps are produced by the {@code backup} container, not by the application: it
 * runs the same PostgreSQL version as the database, so {@code pg_dump} never refuses to
 * work because of a version mismatch, and backups keep running when the application is
 * down. The application mounts that volume read-only and only lists the files, offers
 * them for download and drops a request file when «Сделать сейчас» is pressed.
 *
 * <p>Everything here is filesystem-only and therefore testable without Docker; the
 * format is the one {@code backup/backup.sh} writes.
 */
@Component
public class BackupStore {

    /** Written by {@code backup.sh backup}: the newest run, successful or not. */
    static final String BACKUP_STATUS_FILE = "backup-status.properties";

    /** Written by {@code backup.sh verify}: the newest restore check. */
    static final String VERIFY_STATUS_FILE = "verify-status.properties";

    /**
     * The only names the panel accepts. The pattern is also the download guard: a name
     * that does not match can never point outside the directory.
     */
    private static final Pattern DUMP_NAME = Pattern.compile("gomoku-\\d{4}-\\d{2}-\\d{2}_\\d{6}\\.dump");

    private static final Pattern REQUEST_NAME = Pattern.compile("backup-\\d+\\.request");

    private final Path directory;
    private final Path requestDirectory;

    public BackupStore(
            @Value("${app.backup.directory:/backups}") String directory,
            @Value("${app.backup.request-directory:/requests}") String requestDirectory) {
        this.directory = Path.of(directory);
        this.requestDirectory = Path.of(requestDirectory);
    }

    /** A dump on disk. */
    public record BackupFile(String name, long bytes, Instant createdAt) {
    }

    /** The last run of the backup or of the verification, as the script recorded it. */
    public record BackupStatus(String result, String file, Instant at, String message, String detail) {

        public boolean ok() {
            return "ok".equals(result);
        }
    }

    /** A «back up now» request the container has not picked up yet. */
    public record PendingRequest(String name, Instant requestedAt) {
    }

    /** The path shown on the page, so the owner knows which volume to look at. */
    public String directoryPath() {
        return directory.toString();
    }

    /** False when the volume is not mounted (a local run, a stack without backups). */
    public boolean isAvailable() {
        return Files.isDirectory(directory) && Files.isReadable(directory);
    }

    /** The dumps, newest first. Files that are not dumps (checksums, status) are ignored. */
    public List<BackupFile> backups() {
        if (!isAvailable()) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files
                    .filter(path -> DUMP_NAME.matcher(path.getFileName().toString()).matches())
                    .flatMap(path -> toBackupFile(path).stream())
                    .sorted(Comparator.comparing(BackupFile::name).reversed())
                    .toList();
        } catch (IOException unreadable) {
            return List.of();
        }
    }

    /**
     * The file behind [name], or empty for anything that is not a dump in this directory.
     * {@code name} comes from a URL, so it is checked against the pattern rather than
     * resolved: a name with a slash or {@code ..} never matches.
     */
    public Optional<Path> dump(String name) {
        if (name == null || !DUMP_NAME.matcher(name).matches()) {
            return Optional.empty();
        }
        Path file = directory.resolve(name);
        return Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }

    /** The result of the last backup run, if the container has written one. */
    public Optional<BackupStatus> lastBackup() {
        return readStatus(BACKUP_STATUS_FILE);
    }

    /** The result of the last restore check. */
    public Optional<BackupStatus> lastVerification() {
        return readStatus(VERIFY_STATUS_FILE);
    }

    /** Requests the container has not processed yet; usually empty a second later. */
    public List<PendingRequest> pendingRequests() {
        if (!Files.isDirectory(requestDirectory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(requestDirectory)) {
            return files
                    .filter(path -> REQUEST_NAME.matcher(path.getFileName().toString()).matches())
                    .flatMap(path -> {
                        try {
                            FileTime modified = Files.getLastModifiedTime(path);
                            return Stream.of(new PendingRequest(path.getFileName().toString(),
                                    modified.toInstant()));
                        } catch (IOException gone) {
                            return Stream.empty();
                        }
                    })
                    .sorted(Comparator.comparing(PendingRequest::requestedAt))
                    .toList();
        } catch (IOException unreadable) {
            return List.of();
        }
    }

    /**
     * Asks the container for a backup right now. A file is the whole protocol: the
     * container watches the directory, deletes the request and runs the same script as
     * the schedule. False means the directory could not be written (the volume is not
     * mounted, or the container has not fixed its permissions yet).
     */
    public boolean requestBackup() {
        try {
            Files.createDirectories(requestDirectory);
            Path request = requestDirectory.resolve("backup-" + System.currentTimeMillis() + ".request");
            Files.writeString(request, Instant.now().toString(), StandardCharsets.UTF_8);
            return true;
        } catch (IOException notWritable) {
            return false;
        }
    }

    private Optional<BackupFile> toBackupFile(Path path) {
        try {
            FileTime modified = Files.getLastModifiedTime(path);
            return Optional.of(new BackupFile(
                    path.getFileName().toString(),
                    Files.size(path),
                    modified.toInstant()));
        } catch (IOException vanished) {
            return Optional.empty();
        }
    }

    private Optional<BackupStatus> readStatus(String fileName) {
        Path file = directory.resolve(fileName);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Properties values = new Properties();
            values.load(reader);
            return Optional.of(new BackupStatus(
                    values.getProperty("result", "unknown"),
                    values.getProperty("file", ""),
                    parseInstant(values.getProperty("at")),
                    values.getProperty("message", ""),
                    values.getProperty("detail", "")));
        } catch (IOException | IllegalArgumentException unreadable) {
            return Optional.empty();
        }
    }

    /** A missing or broken timestamp must not hide the rest of the status. */
    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException broken) {
            return null;
        }
    }
}
