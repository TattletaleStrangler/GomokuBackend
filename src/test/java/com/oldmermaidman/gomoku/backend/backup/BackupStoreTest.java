package com.oldmermaidman.gomoku.backend.backup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The backup directory as the panel reads it (FEATURES.md, «Бэкапы»).
 *
 * <p>No Spring and no Docker here: the store is a thin, honest view of the files the
 * backup container writes, so these tests pin down the format and the download guard.
 */
class BackupStoreTest {

    @TempDir
    Path backups;

    @TempDir
    Path requests;

    private BackupStore store() {
        return new BackupStore(backups.toString(), requests.toString());
    }

    private Path dump(String name, String content) throws IOException {
        Path file = backups.resolve(name);
        Files.writeString(file, content);
        return file;
    }

    @Test
    void listsOnlyDumpsAndNewestFirst() throws IOException {
        dump("gomoku-2026-12-04_030000.dump", "old");
        dump("gomoku-2026-12-05_030000.dump", "newest!");
        // The checksum and the status live next to the dumps and must not become rows.
        Files.writeString(backups.resolve("gomoku-2026-12-05_030000.dump.sha256"), "abc");
        Files.writeString(backups.resolve(BackupStore.BACKUP_STATUS_FILE), "result=ok\n");

        var files = store().backups();

        assertThat(files).extracting(BackupStore.BackupFile::name).containsExactly(
                "gomoku-2026-12-05_030000.dump",
                "gomoku-2026-12-04_030000.dump");
        assertThat(files.get(0).bytes()).isEqualTo("newest!".length());
    }

    @Test
    void aForeignNameCanNeverBeDownloaded() throws IOException {
        dump("gomoku-2026-12-05_030000.dump", "dump");
        Files.writeString(backups.resolve("secret.txt"), "not a dump");

        var store = store();

        assertThat(store.dump("gomoku-2026-12-05_030000.dump")).isPresent();
        assertThat(store.dump("secret.txt")).isEmpty();
        assertThat(store.dump("../secret.txt")).isEmpty();
        assertThat(store.dump("gomoku-x.dump")).isEmpty();
        assertThat(store.dump("gomoku-2026-12-05_030000.dump.sha256")).isEmpty();
        assertThat(store.dump(null)).isEmpty();
    }

    @Test
    void readsTheStatusTheScriptWrites() {
        writeStatus(BackupStore.BACKUP_STATUS_FILE, """
                result=ok
                at=2026-12-05T03:00:12Z
                file=gomoku-2026-12-05_030000.dump
                bytes=1234
                message=
                """);
        writeStatus(BackupStore.VERIFY_STATUS_FILE, """
                result=failed
                at=2026-12-01T04:00:00Z
                file=gomoku-2026-12-01_030000.dump
                message=pg_restore failed
                detail=
                """);

        var backup = store().lastBackup().orElseThrow();
        assertThat(backup.result()).isEqualTo("ok");
        assertThat(backup.ok()).isTrue();
        assertThat(backup.at()).isEqualTo(Instant.parse("2026-12-05T03:00:12Z"));
        assertThat(backup.file()).isEqualTo("gomoku-2026-12-05_030000.dump");

        var verify = store().lastVerification().orElseThrow();
        assertThat(verify.ok()).isFalse();
        assertThat(verify.message()).isEqualTo("pg_restore failed");
    }

    @Test
    void aBrokenTimestampDoesNotHideTheRestOfTheStatus() {
        writeStatus(BackupStore.BACKUP_STATUS_FILE, "result=ok\nat=not-a-time\nfile=x.dump\n");

        var status = store().lastBackup().orElseThrow();

        assertThat(status.at()).isNull();
        assertThat(status.result()).isEqualTo("ok");
        assertThat(status.file()).isEqualTo("x.dump");
    }

    @Test
    void anEmptyDirectoryHasNoStatusAndNoRows() {
        var store = store();

        assertThat(store.isAvailable()).isTrue();
        assertThat(store.backups()).isEmpty();
        assertThat(store.lastBackup()).isEmpty();
        assertThat(store.lastVerification()).isEmpty();
    }

    @Test
    void anUnmountedDirectoryIsNotAnError() throws IOException {
        // A regular file where the request directory should be: creating it cannot work,
        // so the panel reports a failed request instead of pretending it was queued.
        Files.writeString(requests.resolve("not-a-directory"), "blocker");
        var store = new BackupStore(
                backups.resolve("missing").toString(),
                requests.resolve("not-a-directory").resolve("requests").toString());

        assertThat(store.isAvailable()).isFalse();
        assertThat(store.backups()).isEmpty();
        assertThat(store.lastBackup()).isEmpty();
        assertThat(store.pendingRequests()).isEmpty();
        assertThat(store.requestBackup()).isFalse();
    }

    @Test
    void aRequestIsAFileTheContainerCanSee() {
        var store = store();

        assertThat(store.requestBackup()).isTrue();

        assertThat(store.pendingRequests()).hasSize(1);
        assertThat(store.pendingRequests().get(0).name()).endsWith(".request");
    }

    @Test
    void pendingRequestsIgnoreForeignFiles() throws IOException {
        Files.writeString(requests.resolve("backup-1700000000000.request"), "now");
        Files.writeString(requests.resolve("notes.txt"), "no");

        assertThat(store().pendingRequests()).hasSize(1);
    }

    @Test
    void theTimeOfTheFileIsTheTimeOfTheDump() throws IOException {
        Path file = dump("gomoku-2026-12-05_030000.dump", "dump");
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-12-05T03:00:00Z")));

        assertThat(store().backups().get(0).createdAt())
                .isEqualTo(Instant.parse("2026-12-05T03:00:00Z"));
    }

    private void writeStatus(String name, String content) {
        try {
            Files.writeString(backups.resolve(name), content);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
