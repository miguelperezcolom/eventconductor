package io.mateu.workflow.worker.http;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Whether a request that failed may have reached the server. The client asks for the body once it has a connection, TLS
 * included, so a request whose body was never asked for is one no server has whole. One without a body is known not to
 * have been sent only by how it failed. In doubt, it was sent.
 */
final class Sending {

    private enum State { NOT_SENT, SENT, GIVEN_UP }

    private final AtomicReference<State> state = new AtomicReference<>(State.NOT_SENT);
    /** Whether the request was handed to the client with a body: until it is handed over, it is not sent. */
    private boolean handedOver;
    private boolean body;

    HttpRequest of(HttpRequest request) {
        handedOver = true;
        var publisher = request.bodyPublisher().orElse(null);
        if (publisher == null || publisher.contentLength() == 0) {
            return request;
        }
        body = true;
        return HttpRequest.newBuilder(request, (name, value) -> true).method(request.method(), new Watched(publisher)).build();
    }

    /** Asked once the exchange has failed: a request found not to have been sent is not sent afterwards either. */
    boolean unsent(IOException failure) {
        return !handedOver
                || failure instanceof ConnectException
                || failure instanceof HttpConnectTimeoutException
                || failure instanceof SSLHandshakeException
                || (body && state.compareAndSet(State.NOT_SENT, State.GIVEN_UP));
    }

    private final class Watched implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher publisher;

        Watched(HttpRequest.BodyPublisher publisher) {
            this.publisher = publisher;
        }

        @Override
        public long contentLength() {
            return publisher.contentLength();
        }

        @Override
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            if (!state.compareAndSet(State.NOT_SENT, State.SENT) && state.get() == State.GIVEN_UP) {
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                    }

                    @Override
                    public void cancel() {
                    }
                });
                subscriber.onError(new IOException("the request was given up"));
                return;
            }
            publisher.subscribe(subscriber);
        }
    }
}
