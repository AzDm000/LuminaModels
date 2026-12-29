package com.lumina.models.server;

import com.lumina.models.config.ModelConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 服务端文件级内容寻址 Blob 池（config/lumina_models/blobs/<sha256>.gz）与 CDN 批量发布。
 * 同时负责统计 0 级全局存储总量（涵盖可信库 uploads/ 与内容寻址 blobs/）。
 */
public final class BlobStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModels");

    private BlobStore() {}

    public static Path blobsDir() {
        return ModelConfig.dir().resolve("blobs");
    }

    public static Path blobPath(String sha256) {
        return blobsDir().resolve(sha256.toLowerCase(Locale.ROOT) + ".gz");
    }

    public static boolean isValidHash(String sha256) {
        if (sha256 == null || sha256.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = sha256.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    public static boolean hasBlob(String sha256) {
        return isValidHash(sha256) && Files.isRegularFile(blobPath(sha256));
    }

    public static void putBlob(String sha256, byte[] gzippedBytes) throws IOException {
        Files.createDirectories(blobsDir());
        Files.write(blobPath(sha256), gzippedBytes);
    }

    /** 统计 0 级上限对应的全局已存资源总量（blobs/ + uploads/）。 */
    public static long totalStoredBytes() {
        return directoryBytes(blobsDir()) + directoryBytes(ModelConfig.dir().resolve("uploads"));
    }

    private static long directoryBytes(Path dir) {
        if (!Files.isDirectory(dir)) return 0L;
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    /** 将本次新增的 gzip Blob 批量发布至阿里云 CDN /mc-models/blobs/ 目录。 */
    public static void publishBlobsToCdn(List<String> hashes) throws Exception {
        if (hashes == null || hashes.isEmpty()) return;
        ModelConfig cfg = ModelConfig.get();
        List<String> localFiles = new ArrayList<>();
        for (String h : hashes) {
            if (!isValidHash(h)) continue;
            Path p = blobPath(h);
            if (Files.isRegularFile(p)) {
                localFiles.add(p.toString());
            }
        }
        if (localFiles.isEmpty()) return;

        // 确保远端 blobs 目录存在
        run(List.of(
            "ssh", "-i", cfg.cdnSshKey,
            "-o", "StrictHostKeyChecking=no",
            "-o", "BatchMode=yes",
            "-o", "ConnectTimeout=10",
            cfg.cdnHost,
            "mkdir -p '" + cfg.cdnRoot + "/blobs'"
        ), 60);

        List<String> scpCmd = new ArrayList<>();
        scpCmd.add("scp");
        scpCmd.add("-i");
        scpCmd.add(cfg.cdnSshKey);
        scpCmd.add("-o");
        scpCmd.add("StrictHostKeyChecking=no");
        scpCmd.add("-o");
        scpCmd.add("BatchMode=yes");
        scpCmd.add("-o");
        scpCmd.add("ConnectTimeout=10");
        scpCmd.addAll(localFiles);
        scpCmd.add(cfg.cdnHost + ":" + cfg.cdnRoot + "/blobs/");
        run(scpCmd, 180);

        run(List.of(
            "ssh", "-i", cfg.cdnSshKey,
            "-o", "StrictHostKeyChecking=no",
            "-o", "BatchMode=yes",
            "-o", "ConnectTimeout=10",
            cfg.cdnHost,
            "chmod 644 '" + cfg.cdnRoot + "/blobs/'*.gz"
        ), 60);

        LOGGER.info("[LuminaModels] Published {} new blob(s) to CDN {}/blobs/", localFiles.size(), cfg.cdnRoot);
    }

    private static void run(List<String> command, int timeoutSeconds) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("命令超时: " + command.get(0));
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException(command.get(0) + " 失败(" + process.exitValue() + "): " + output.trim());
        }
    }
}
