package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.streamarr.server.graphql.dataloaders.ReaderLoaderKey;
import com.streamarr.server.graphql.dataloaders.ShareHouseholdDataLoader;
import com.streamarr.server.graphql.dataloaders.ShareProfileDataLoader;
import com.streamarr.server.graphql.dataloaders.ShareRequesterNameDataLoader;
import com.streamarr.server.graphql.dto.HouseholdSummary;
import com.streamarr.server.graphql.dto.ProfileShareDetails;
import com.streamarr.server.graphql.dto.ProfileSummary;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.identity.ShareProfile;
import com.streamarr.server.services.identity.ShareReference;
import graphql.schema.DataFetchingEnvironment;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.dataloader.DataLoader;

/**
 * The parties a share names, each loaded for the reader who asks and null when hidden, and whether
 * that reader sent the share request.
 */
@DgsComponent
@RequiredArgsConstructor
public class ProfileSharePartiesResolver {

  private final AuthorizationService authorizationService;

  @DgsData(parentType = "ProfileShare", field = "profile")
  public CompletableFuture<ProfileSummary> profile(DataFetchingEnvironment dfe) {
    return fromShareProfile(dfe, ProfileSummary::from);
  }

  @DgsData(parentType = "ProfileShare", field = "visitingProfile")
  public CompletableFuture<Boolean> visitingProfile(DataFetchingEnvironment dfe) {
    return fromShareProfile(dfe, ShareProfile::visitingProfile);
  }

  @DgsData(parentType = "ProfileShare", field = "requestedByDisplayName")
  public CompletableFuture<String> requestedByDisplayName(DataFetchingEnvironment dfe) {
    DataLoader<ReaderLoaderKey<ShareReference>, String> loader =
        dfe.getDataLoader(ShareRequesterNameDataLoader.NAME);
    return loader.load(keyOf(dfe));
  }

  // Whether the reader sent the share request still tells who asked, so it goes to the readers of
  // the share's Profile: the target Household's side stops hearing it once the share is over.
  @DgsData(parentType = "ProfileShare", field = "requestedByReader")
  public CompletableFuture<Boolean> requestedByReader(DataFetchingEnvironment dfe) {
    ProfileShareDetails share = dfe.getSource();
    var reader = authorizationService.currentIdentity().accountId();
    var madeByReader = share.parties().requestedBy().map(reader::equals).orElse(false);
    return fromShareProfile(dfe, _ -> madeByReader);
  }

  @DgsData(parentType = "ProfileShare", field = "household")
  public CompletableFuture<HouseholdSummary> household(DataFetchingEnvironment dfe) {
    return householdOf(dfe);
  }

  // Why the server withdrew a share request tells what became of its Profile or its requester, so
  // it is for the readers who see the share's Household: the Profile's side and ServerAdmins.
  @DgsData(parentType = "ProfileShare", field = "invalidationReason")
  public CompletableFuture<String> invalidationReason(DataFetchingEnvironment dfe) {
    ProfileShareDetails share = dfe.getSource();
    if (share.invalidationReason() == null) {
      return CompletableFuture.completedFuture(null);
    }

    return householdOf(dfe)
        .thenApply(household -> household == null ? null : share.invalidationReason());
  }

  private CompletableFuture<HouseholdSummary> householdOf(DataFetchingEnvironment dfe) {
    DataLoader<ReaderLoaderKey<ShareReference>, HouseholdSummary> loader =
        dfe.getDataLoader(ShareHouseholdDataLoader.NAME);
    return loader.load(keyOf(dfe));
  }

  // A reader who may not see the share's Profile loads none, so each field read from it is null.
  private <T> CompletableFuture<T> fromShareProfile(
      DataFetchingEnvironment dfe, Function<ShareProfile, T> shown) {
    DataLoader<ReaderLoaderKey<ShareReference>, ShareProfile> loader =
        dfe.getDataLoader(ShareProfileDataLoader.NAME);
    return loader.load(keyOf(dfe)).thenApply(shared -> shared == null ? null : shown.apply(shared));
  }

  private ReaderLoaderKey<ShareReference> keyOf(DataFetchingEnvironment dfe) {
    ProfileShareDetails share = dfe.getSource();
    return new ReaderLoaderKey<>(authorizationService.currentIdentity(), share.parties());
  }
}
