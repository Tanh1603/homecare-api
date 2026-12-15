package com.homecare.review.security;

import org.springframework.stereotype.Component;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;

/**
 * Review domain access policy enforcing personal-mode customer mutations and org-scoped reads.
 */
@Component
public class ReviewAccessPolicy {

    public void assertCanMutatePersonalReview(ActorContext actor) {
        if (actor.mode() != AccessMode.PERSONAL) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
    }

    public void assertCanReadOrgReviews(ActorContext actor) {
        if (actor.mode() != AccessMode.ORGANIZATION || actor.organizationId() == null) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Organization context and membership required.");
        }
        boolean allowed = actor.hasOrgRole("ORG_OWNER", "ORG_ADMIN", "ORG_STAFF", "ORG_DISPATCHER")
                || actor.hasOrgPermission(RbacConstants.PERM_BOOKING_READ)
                || actor.hasOrgPermission(RbacConstants.PERM_ORDER_READ);
        if (!allowed) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Insufficient organization permissions to read reviews.");
        }
    }
}
