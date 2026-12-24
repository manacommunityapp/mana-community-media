package com.manacommunity.media.security;

import com.manacommunity.common.exception.UnauthorizedActionException;
import com.manacommunity.common.security.TenantAccessGuard;
import com.manacommunity.common.user.security.UserPrincipal;
import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.AccessLevel;
import com.manacommunity.media.domain.entity.MediaFile.FileStatus;
import com.manacommunity.media.domain.entity.MediaFile.MediaType;
import com.manacommunity.media.domain.entity.MediaFile.ModerationStatus;
import com.manacommunity.media.domain.entity.MediaFile.OwnerType;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Who may see, attach and remove media.
 *
 * <p>Public files are open to the community. A private file is open to its uploader, to the person
 * it is about, and to the community's managers. Other owners (event, vendor, ...) live in other
 * services, so their id cannot be checked here.</p>
 */
public final class MediaAccessGuard {

    private static final Set<OwnerType> PERSONAL = Set.of(OwnerType.USER, OwnerType.PROFILE);
    private static final Set<ModerationStatus> BLOCKED =
            Set.of(ModerationStatus.QUARANTINED, ModerationStatus.REJECTED);

    private MediaAccessGuard() {}

    public static boolean canRead(UserPrincipal caller, MediaFile file) {
        if (!TenantAccessGuard.inSameCommunity(caller, file.getCommunityId())
                || file.getStatus() == FileStatus.PENDING_UPLOAD || file.getStatus() == FileStatus.HARD_DELETED) {
            return false;
        }
        if (TenantAccessGuard.isManager(caller)) {
            return true; // including deleted and quarantined files, to review them
        }
        return file.getStatus() == FileStatus.ACTIVE && !BLOCKED.contains(file.getModerationStatus())
                && (file.getAccessLevel() == AccessLevel.PUBLIC
                    || caller.getId().equals(file.getUploadedBy()) || isAbout(caller, file));
    }

    /** Files stored before uploaders were recorded can be removed by the person they are about. */
    public static void assertCanDelete(UserPrincipal caller, MediaFile file) {
        boolean own = file.getUploadedBy() == null
                ? isAbout(caller, file) : file.getUploadedBy().equals(caller.getId());
        if (!own && !TenantAccessGuard.isManager(caller)) {
            throw new UnauthorizedActionException(
                    "Access denied: only the uploader or a community admin can delete this");
        }
    }

    /** The owner id to store: people attach files to themselves, managers to anyone. */
    public static Long resolveOwnerId(UserPrincipal caller, OwnerType type, Long requested) {
        boolean manager = TenantAccessGuard.isManager(caller);
        if (PERSONAL.contains(type)) {
            Long ownerId = requested != null ? requested : caller.getId();
            if (!manager && !caller.getId().equals(ownerId)) {
                throw new UnauthorizedActionException("Access denied: cannot attach files to another user");
            }
            return ownerId;
        }
        if (type == OwnerType.COMMUNITY) {
            Long own = TenantAccessGuard.ownCommunityId(caller);
            if (!manager || (requested != null && !own.equals(requested))) {
                throw new UnauthorizedActionException("Access denied: community admin role required");
            }
            return own;
        }
        return requested;
    }

    /** The active files of the caller's community that {@link #canRead} allows; null filters are ignored. */
    public static Specification<MediaFile> visibleTo(UserPrincipal caller, OwnerType ownerType,
                                                     Long ownerId, MediaType mediaType) {
        Long communityId = TenantAccessGuard.ownCommunityId(caller);
        return (file, query, cb) -> {
            List<Predicate> all = new ArrayList<>();
            all.add(cb.equal(file.get("communityId"), communityId));
            all.add(cb.equal(file.get("status"), FileStatus.ACTIVE));
            all.add(cb.not(file.get("moderationStatus").in(BLOCKED)));
            if (ownerType != null) all.add(cb.equal(file.get("ownerType"), ownerType));
            if (ownerId != null) all.add(cb.equal(file.get("ownerId"), ownerId));
            if (mediaType != null) all.add(cb.equal(file.get("mediaType"), mediaType));
            if (!TenantAccessGuard.isManager(caller)) {
                all.add(cb.or(
                        cb.equal(file.get("accessLevel"), AccessLevel.PUBLIC),
                        cb.equal(file.get("uploadedBy"), caller.getId()),
                        cb.and(file.get("ownerType").in(PERSONAL),
                                cb.equal(file.get("ownerId"), caller.getId()))));
            }
            return cb.and(all.toArray(Predicate[]::new));
        };
    }

    private static boolean isAbout(UserPrincipal caller, MediaFile file) {
        return PERSONAL.contains(file.getOwnerType()) && caller.getId().equals(file.getOwnerId());
    }
}
