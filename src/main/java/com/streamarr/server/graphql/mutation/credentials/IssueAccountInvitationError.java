package com.streamarr.server.graphql.mutation.credentials;

import com.streamarr.server.graphql.mutation.MutationError;

/**
 * The errors of both ways to issue an Account invitation; record names are the schema type names
 * DGS resolves by.
 */
public sealed interface IssueAccountInvitationError extends MutationError
    permits EmailRequiredError,
        EmailInvalidError,
        EmailAlreadyUsedError,
        ProfileNameRequiredError,
        ProfileNameTakenError,
        HouseholdNotFoundError,
        RestrictedFirstAccountError,
        RestrictedHouseholdAdminError,
        EligibleProfileManagerRequiredError,
        MaximumAllowedRatingAgeInvalidError,
        ProfileManagerNotEligibleError,
        LinkProfileRequiredError,
        LinkProfileNotFoundError,
        ProfileAlreadyLinkedError,
        ProfileNotInHouseholdError,
        HouseholdToRequestAgainNotFoundError,
        HouseholdToRequestAgainNotSharedError {}
