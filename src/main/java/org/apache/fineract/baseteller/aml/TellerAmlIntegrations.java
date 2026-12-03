package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class TellerAmlIntegrations {

  /** Resolves all applicable parties from an approved authority, scoped to the supplied tenant. */
  public interface PartyDirectory {
    RelatedParties resolve(String tenant, long customerId, CustomerType type);
  }

  /** A successful return acknowledges durable, idempotent receipt keyed by notification ID. */
  public interface NotificationSink {
    void deliver(Notification notification);
  }

  /** Validates signer authority, physical/digital evidence, and binding to the exact document. */
  public interface SignatureVerifier {
    VerifiedSignature verify(SignatureRequest request);
  }

  private final ObjectProvider<TellerAmlProviderAdapter> screening;
  private final ObjectProvider<PartyDirectory> directory;
  private final ObjectProvider<NotificationSink> notifications;
  private final ObjectProvider<SignatureVerifier> signatures;
  private final ThreadPoolExecutor calls =
      new ThreadPoolExecutor(
          0,
          8,
          30,
          TimeUnit.SECONDS,
          new SynchronousQueue<>(),
          Thread.ofPlatform().daemon().name("teller-aml-io-", 0).factory());

  TellerAmlProviderAdapter screening() {
    return screening.getIfUnique();
  }

  PartyDirectory directory() {
    return directory.getIfUnique();
  }

  NotificationSink notifications() {
    return notifications.getIfUnique();
  }

  SignatureVerifier signatures() {
    return signatures.getIfUnique();
  }

  <T> T call(Callable<T> operation) {
    try {
      var future = calls.submit(operation);
      try {
        return future.get(3, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        throw new Unavailable("INTERRUPTED");
      } catch (TimeoutException e) {
        future.cancel(true);
        throw new Unavailable("TIMEOUT");
      } catch (ExecutionException e) {
        throw new Unavailable("ADAPTER_ERROR");
      }
    } catch (RejectedExecutionException e) {
      throw new Unavailable("CAPACITY_UNAVAILABLE");
    }
  }

  @PreDestroy
  void shutdown() {
    calls.shutdownNow();
  }

  static final class Unavailable extends RuntimeException {
    Unavailable(String reason) {
      super(reason);
    }
  }
}
