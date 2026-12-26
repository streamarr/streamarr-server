package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import java.util.List;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Ends the operations of each subscription field that receives other server instances' changes
 * through NATS when this server instance reconnects to NATS, because it may have missed changes.
 */
@Component
@ConditionalOnNats
class NatsFedSubscriptions {

  NatsFedSubscriptions(@NonNull NatsMessaging nats, @NonNull List<NatsFedOperations> operations) {
    nats.whenReconnected(() -> operations.forEach(NatsFedOperations::endForMissedChanges));
  }
}
