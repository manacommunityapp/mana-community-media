package com.manacommunity.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.manacommunity.media.config.FfmpegProperties;
import com.manacommunity.media.dto.MediaMetadata;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * FFmpeg/FFprobe wrapper for video and audio metadata extraction, thumbnail capture,
 * MP4/M4A transcoding, and HLS packaging. Gracefully degrades when FFmpeg is not installed.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AudioVideoProcessingService {

    private final FfmpegProperties ffmpegProperties;
    private final ObjectMapper objectMapper;

    public boolean isAudio(String mimeType) {
        return mimeType != null && mimeType.startsWith("audio/");
    }

    public boolean isVideo(String mimeType) {
        return mimeType != null && mimeType.startsWith("video/");
    }

    public boolean isFfmpegAvailable() {
        if (!ffmpegProperties.enabled()) {
            return false;
        }
        return canExecute(ffmpegProperties.effectiveFfmpegPath(), "-version");
    }

    public boolean isFfprobeAvailable() {
        if (!ffmpegProperties.enabled()) {
            return false;
        }
        return canExecute(ffmpegProperties.effectiveFfprobePath(), "-version");
    }

    public Optional<MediaMetadata> probeMetadata(Path inputFile) {
        if (!isFfprobeAvailable() || !Files.exists(inputFile)) {
            return Optional.empty();
        }
        List<String> cmd = List.of(
                ffmpegProperties.effectiveFfprobePath(),
                "-v", "quiet",
                "-print_format", "json",
                "-show_format",
                "-show_streams",
                inputFile.toAbsolutePath().toString()
        );
        Optional<String> stdout = runCommand(cmd);
        if (stdout.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(stdout.get());
            JsonNode format = root.path("format");
            Double duration = format.hasNonNull("duration")
                    ? Double.parseDouble(format.get("duration").asText()) : null;
            Integer bitrateKbps = format.hasNonNull("bit_rate")
                    ? (int) (Long.parseLong(format.get("bit_rate").asText()) / 1000L) : null;

            Integer width = null;
            Integer height = null;
            String videoCodec = null;
            String audioCodec = null;

            for (JsonNode stream : root.path("streams")) {
                String codecType = stream.path("codec_type").asText("");
                if ("video".equals(codecType) && videoCodec == null) {
                    videoCodec = stream.path("codec_name").asText(null);
                    if (stream.hasNonNull("width")) width = stream.get("width").asInt();
                    if (stream.hasNonNull("height")) height = stream.get("height").asInt();
                } else if ("audio".equals(codecType) && audioCodec == null) {
                    audioCodec = stream.path("codec_name").asText(null);
                }
            }
            return Optional.of(new MediaMetadata(duration, width, height, videoCodec, audioCodec, bitrateKbps));
        } catch (Exception e) {
            log.warn("Failed to parse ffprobe output: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public boolean extractVideoThumbnail(Path inputFile, Path outputJpg) {
        if (!isFfmpegAvailable()) return false;
        List<String> cmd = List.of(
                ffmpegProperties.effectiveFfmpegPath(),
                "-y",
                "-ss", "00:00:01",
                "-i", inputFile.toAbsolutePath().toString(),
                "-vframes", "1",
                "-vf", "scale=300:-1",
                outputJpg.toAbsolutePath().toString()
        );
        return runCommand(cmd).isPresent() && Files.exists(outputJpg);
    }

    public boolean transcodeVideoMp4(Path inputFile, Path outputMp4) {
        if (!isFfmpegAvailable()) return false;
        List<String> cmd = List.of(
                ffmpegProperties.effectiveFfmpegPath(),
                "-y",
                "-i", inputFile.toAbsolutePath().toString(),
                "-c:v", "libx264",
                "-preset", "fast",
                "-crf", "23",
                "-c:a", "aac",
                "-b:a", "128k",
                "-movflags", "+faststart",
                outputMp4.toAbsolutePath().toString()
        );
        return runCommand(cmd).isPresent() && Files.exists(outputMp4);
    }

    public boolean transcodeAudioM4a(Path inputFile, Path outputM4a) {
        if (!isFfmpegAvailable()) return false;
        List<String> cmd = List.of(
                ffmpegProperties.effectiveFfmpegPath(),
                "-y",
                "-i", inputFile.toAbsolutePath().toString(),
                "-vn",
                "-c:a", "aac",
                "-b:a", "128k",
                "-movflags", "+faststart",
                outputM4a.toAbsolutePath().toString()
        );
        return runCommand(cmd).isPresent() && Files.exists(outputM4a);
    }

    public boolean packageHls(Path inputFile, Path outputPlaylist) {
        if (!isFfmpegAvailable()) return false;
        String segmentPattern = outputPlaylist.getParent().resolve("seg_%03d.ts").toAbsolutePath().toString();
        List<String> cmd = List.of(
                ffmpegProperties.effectiveFfmpegPath(),
                "-y",
                "-i", inputFile.toAbsolutePath().toString(),
                "-c:v", "libx264",
                "-preset", "fast",
                "-c:a", "aac",
                "-hls_time", String.valueOf(ffmpegProperties.effectiveHlsSegmentSeconds()),
                "-hls_playlist_type", "vod",
                "-hls_segment_filename", segmentPattern,
                outputPlaylist.toAbsolutePath().toString()
        );
        return runCommand(cmd).isPresent() && Files.exists(outputPlaylist);
    }

    private boolean canExecute(String binary, String arg) {
        try {
            Process p = new ProcessBuilder(binary, arg)
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private Optional<String> runCommand(List<String> cmd) {
        try {
            Process process = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start();
            byte[] out = process.getInputStream().readAllBytes();
            boolean finished = process.waitFor(ffmpegProperties.effectiveTimeoutSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                log.warn("FFmpeg command timed out: {}", cmd.get(0));
                return Optional.empty();
            }
            String text = new String(out, StandardCharsets.UTF_8);
            if (process.exitValue() != 0) {
                log.warn("FFmpeg exited with code {}: {}", process.exitValue(), text);
                return Optional.empty();
            }
            return Optional.of(text);
        } catch (IOException e) {
            log.warn("Failed to execute {}: {}", cmd.get(0), e.getMessage());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
