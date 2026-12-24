package com.manacommunity.media.domain.repository;

import com.manacommunity.media.domain.entity.MediaProcessingJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface MediaProcessingJobRepository extends JpaRepository<MediaProcessingJob, Long> {

    List<MediaProcessingJob> findByMediaFileIdOrderByCreatedAtDesc(Long mediaFileId);
}
