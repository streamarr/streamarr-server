package com.streamarr.server.graphql.architecturefixture;

import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsMutation;
import com.netflix.graphql.dgs.DgsQuery;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.web.bind.annotation.GetMapping;

/** Surfaces for {@code TitleSurfaceTest}. None of them is a Spring component. */
public final class TitleSurfaceFixtures {

  private TitleSurfaceFixtures() {}

  /** Asks for the policy in a service, from a lambda. */
  public record PolicyFollowingQuery(
      AuthorizationService authorizationService, TitleVisibilityService titleVisibilityService) {

    @DgsQuery
    public boolean series(UUID id) {
      BooleanSupplier check =
          () -> titleVisibilityService.mayLookUp(authorizationService.currentIdentity(), id);
      return check.getAsBoolean();
    }
  }

  /** Knows who asks, but not what that Profile may see. */
  public record PolicySkippingQuery(AuthorizationService authorizationService) {

    @DgsQuery
    public String movie() {
      return authorizationService.currentIdentity().toString();
    }
  }

  /** A field of a visible title that leads to another title. */
  public static final class PolicySkippingTitleField {

    @DgsData(parentType = "Movie", field = "similarMovies")
    public List<UUID> similarMovies() {
      return List.of();
    }
  }

  /** Answers without a title, but tells by its answer that one exists. */
  public static final class PolicySkippingMutation {

    @DgsMutation
    public boolean addToWatchlist(UUID itemId) {
      return itemId != null;
    }
  }

  public static final class PolicySkippingEndpoint {

    @GetMapping("/poster")
    public byte[] poster() {
      return new byte[0];
    }
  }
}
