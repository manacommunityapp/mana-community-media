package com.manacommunity.media.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for FFmpeg / FFprobe media processing.
 */
@ConfigurationProperties(prefix = "media.ffmpeg")
public record FfmpegProperties(
        boolean enabled,
        String ffmpegPath,
        String ffprobePath,
        int timeoutSeconds,
        int hlsSegmentSeconds
) {
    public String effectiveFfmpegPath() {
        return (ffmpegPath == null || ffmpegPath.isBlank()) ? "ffmpeg" : ffmpegPath;
    }

    public String effectiveFfprobePath() {
        return (ffprobePath == null || ffprobePath.isBlank()) ? "ffprobe" : ffprobePath;
    }

    public int effectiveTimeoutSeconds() {
        return timeoutSeconds > 0 ? timeoutSeconds : 180;
    }

    public int effectiveHlsSegmentSeconds() {
        return hlsSegmentSeconds > 0 ? hlsSegmentSeconds : 6;
    }
}
