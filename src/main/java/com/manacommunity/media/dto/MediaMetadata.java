package com.manacommunity.media.dto;

/**
 * Technical metadata extracted from a video or audio file via FFprobe.
 */
public record MediaMetadata(
        Double durationSeconds,
        Integer widthPx,
        Integer heightPx,
        String videoCodec,
        String audioCodec,
        Integer bitrateKbps
) {}
