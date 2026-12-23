package org.booklore.service.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import javax.net.ssl.SSLException;
import java.net.UnknownHostException;
import java.util.function.Supplier;

@Slf4j
final class RagHttpRetry {
    private static final int MAX_ATTEMPTS = 4;
    // Count retries only on the sync worker, never concurrent chat requests.
    static final ScopedValue<Runnable> ON_RETRY = ScopedValue.newInstance();

    private RagHttpRetry() {}

    static <T> T execute(String operation, Supplier<T> request) {
        for (int attempt = 1; ; attempt++) {
            try {
                return request.get();
            } catch (RestClientException ex) {
                if (attempt >= MAX_ATTEMPTS || Thread.currentThread().isInterrupted() || !isTransient(ex)) {
                    throw ex;
                }
                long delay = 500L << (attempt - 1);
                log.warn("{} failed ({}), retrying in {} ms (attempt {}/{})", operation,
                        ex.getClass().getSimpleName(), delay, attempt + 1, MAX_ATTEMPTS);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
                if (ON_RETRY.isBound()) ON_RETRY.get().run();
            }
        }
    }

    private static boolean isTransient(RestClientException ex) {
        if (ex instanceof RestClientResponseException response) {
            return switch (response.getStatusCode().value()) {
                case 502, 503, 504 -> true;
                default -> false;
            };
        }
        if (!(ex instanceof ResourceAccessException)) return false;
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException || cause instanceof UnknownHostException
                    || cause instanceof InterruptedException) return false;
        }
        return true;
    }
}
