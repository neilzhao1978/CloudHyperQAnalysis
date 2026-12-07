package com.cib.hyperqcloud;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import static org.assertj.core.api.Assertions.*;

class ApiErrorsTest {
    private final ApiErrors errors = new ApiErrors();

    @Test void writesNothingToAClientThatDisconnected() {
        assertThat(errors.unexpected(new AsyncRequestNotUsableException("Servlet container error notification for disconnected client")))
                .isNull();
        // Tomcat reports a closed connection as ClientAbortException, an IOException with this class name.
        assertThat(errors.unexpected(new ClientAbortException(new IOException("An established connection was aborted"))))
                .isNull();
    }

    @Test void reportsOtherFailuresAsServerErrors() {
        assertThat(errors.unexpected(new IllegalStateException("boom")).getStatusCode().value()).isEqualTo(500);
    }

    /** Stands in for org.apache.catalina.connector.ClientAbortException, which Spring matches by simple name. */
    private static final class ClientAbortException extends IOException {
        ClientAbortException(Throwable cause) { super(cause); }
    }
}
