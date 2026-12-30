package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.llm.ModelHttpException;
import com.remond.speechgateway.provider.atd.store.StoreException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CallFailureTest {
    @Test void classifyOnlyKnownPermanentProviderFailures() {
        for (int status:new int[]{400,404,405,415,422})
            assertEquals(CallFailure.MODEL_REQUEST,CallFailure.provider(new ModelHttpException(status)));
        for (int status:new int[]{401,403})
            assertEquals(CallFailure.MODEL_AUTH,CallFailure.provider(new ModelHttpException(status)));
        for (int status:new int[]{408,429,500,502,503,504})
            assertNull(CallFailure.provider(new ModelHttpException(status)));
        for (var err:new IOException[]{new UnknownHostException(),new NoRouteToHostException(),
                new ConnectException(),new SSLException("private")})
            assertEquals(CallFailure.MODEL_CONNECTION,CallFailure.provider(err));
        assertNull(CallFailure.provider(new SocketTimeoutException()));
        assertNull(CallFailure.provider(new IOException("private")));
    }

    @Test void storedFailuresUseExclusiveSafeCodesAndNeverRawText() {
        for (var category:StoreException.Reason.values()) {
            var reason=CallFailure.store(new StoreException(category));
            assertSame(reason,CallFailure.known(reason.code()));
            assertTrue(reason.code().matches("atd_[a-z_]+"));
            assertNull(CallFailure.known(reason.code()+" private"));
        }
        assertNull(CallFailure.known(null));
    }
}
