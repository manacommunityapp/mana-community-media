package com.manacommunity.media.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Client confirms that the direct upload to S3 has completed.
 * Everything else was fixed when the upload URL was issued; other fields sent here are ignored.
 */
public record ConfirmUploadRequest(@NotBlank String s3Key) {}
