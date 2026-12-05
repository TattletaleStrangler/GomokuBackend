package com.oldmermaidman.gomoku.backend.backup.web;

import com.oldmermaidman.gomoku.backend.backup.BackupStore;
import com.oldmermaidman.gomoku.backend.moderation.web.AdminCounters;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The backup page of the admin panel (FEATURES.md, «Бэкапы»).
 *
 * <p>It shows what the backup container has produced, whether the last restore check
 * passed, and lets the owner download a dump — the manual copy off the server, which is
 * the only protection against losing the server itself. The panel is locked to the owner
 * and to local callers (USER_ACTION.md §12), so a dump with accounts and games never
 * leaves by an unauthenticated route.
 */
@Controller
@RequestMapping("/admin/backups")
public class BackupAdminController {

    /** Timestamps are UTC everywhere in the stack, so the page says so instead of using the host zone. */
    private static final DateTimeFormatter AT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final BackupStore backups;
    private final AdminCounters counters;

    public BackupAdminController(BackupStore backups, AdminCounters counters) {
        this.backups = backups;
        this.counters = counters;
    }

    /** One row of the dump table, with the numbers and times already formatted. */
    public record BackupRow(String name, String size, String createdAt) {
    }

    /** The status cards, formatted the same way. */
    public record StatusView(String result, String at, String file, String message, String detail) {
    }

    @GetMapping
    public String page(@RequestParam(required = false) String requested, Model model) {
        counters.add(model);
        model.addAttribute("available", backups.isAvailable());
        model.addAttribute("directory", backups.directoryPath());
        model.addAttribute("rows", backups.backups().stream().map(this::row).toList());
        model.addAttribute("lastBackup", backups.lastBackup().map(this::status).orElse(null));
        model.addAttribute("lastVerify", backups.lastVerification().map(this::status).orElse(null));
        model.addAttribute("pending", backups.pendingRequests().size());
        model.addAttribute("requested", requested);
        return "admin/backups";
    }

    /**
     * The button asks the container, not the application: the app image has no
     * {@code pg_dump} on purpose (the backup image matches the database version). The
     * answer is a file the container watches, so the redirect says whether that worked.
     */
    @PostMapping("/run")
    public String run() {
        return "redirect:/admin/backups?requested=" + (backups.requestBackup() ? "ok" : "failed");
    }

    /** Streams one dump; only the exact names the script produces are accepted. */
    @GetMapping("/download/{name}")
    public ResponseEntity<Resource> download(@PathVariable String name) throws IOException {
        var dump = backups.dump(name);
        if (dump.isEmpty()) {
            // Not an exception on purpose: a thrown status would be handled by the error
            // page, which is not part of the admin chain and would answer with the API's
            // 401 instead of the 404 the caller deserves.
            return ResponseEntity.notFound().build();
        }
        Path file = dump.get();
        long size = Files.size(file);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(name).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(size)
                .body(new FileSystemResource(file));
    }

    private BackupRow row(BackupStore.BackupFile file) {
        return new BackupRow(
                file.name(),
                size(file.bytes()),
                AT.format(file.createdAt()));
    }

    private StatusView status(BackupStore.BackupStatus status) {
        return new StatusView(
                status.result(),
                status.at() == null ? "—" : AT.format(status.at()),
                status.file().isBlank() ? "—" : status.file(),
                status.message(),
                status.detail());
    }

    /** Bytes as the owner reads them: a dump of this database is a few hundred kilobytes. */
    static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " Б";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.0f КБ", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f МБ", bytes / (1024.0 * 1024.0));
    }
}
