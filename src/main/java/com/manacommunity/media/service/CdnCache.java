package com.manacommunity.media.service;

import com.manacommunity.media.config.S3Properties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;

import java.util.List;
import java.util.UUID;

/** Drops cached copies of public files, which the CDN keeps serving after the stored file is gone. */
@Slf4j
@Component
@RequiredArgsConstructor
public class CdnCache {

    private final CloudFrontClient cloudFront;
    private final S3Properties props;

    /**
     * Never fails the caller: the stored file is already out of reach, and undoing that because
     * the CDN did not answer would be worse. Cached copies then last until the CDN expires them.
     */
    public void clear(List<String> keys) {
        if (!StringUtils.hasText(props.cloudfrontDistributionId())) {
            log.warn("CLOUDFRONT_DISTRIBUTION_ID is not set: cached copies of {} stay until the CDN expires them", keys);
            return;
        }
        List<String> paths = keys.stream().map(key -> "/" + key).toList();
        try {
            cloudFront.createInvalidation(r -> r
                    .distributionId(props.cloudfrontDistributionId())
                    .invalidationBatch(b -> b
                            .callerReference(UUID.randomUUID().toString())
                            .paths(p -> p.quantity(paths.size()).items(paths))));
        } catch (RuntimeException ex) {
            log.error("Could not clear {} from the CDN; cached copies stay until they expire", keys, ex);
        }
    }
}
