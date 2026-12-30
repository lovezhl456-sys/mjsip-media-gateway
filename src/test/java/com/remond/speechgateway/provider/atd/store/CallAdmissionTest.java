package com.remond.speechgateway.provider.atd.store;

import java.math.BigDecimal;
import java.net.URI;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CallAdmissionTest {
    private ModelProfile profile(String budget,String limit,String price) {
        return new ModelProfile("local",1,URI.create("http://127.0.0.1:19400/v1/chat/completions"),
                "mock","",2000,99,new BigDecimal(price),new BigDecimal(price),
                new BigDecimal(budget),new BigDecimal(limit),false);
    }

    @Test void admissionRejectsOnlyDefinitelyUnaffordableCallsWithoutReserving() {
        var profile=profile("1","0","1");
        MysqlVoiceStore.checkAdmission(profile,new BigDecimal("0.999900"));
        for (String allocated:new String[]{"0.999901","1","1.1"}) {
            var error=assertThrows(StoreException.class,
                    ()->MysqlVoiceStore.checkAdmission(profile,new BigDecimal(allocated)));
            assertEquals(StoreException.Reason.BUDGET,error.reason());
        }
        MysqlVoiceStore.checkAdmission(profile("0","0","0"),BigDecimal.ZERO);
    }

    @Test void optionalCallLimitAppliesSeparatelyFromRemainingProfileBudget() {
        MysqlVoiceStore.checkAdmission(profile("1","0.0001","1"),BigDecimal.ZERO);
        var error=assertThrows(StoreException.class,
                ()->MysqlVoiceStore.checkAdmission(profile("1","0.000099","1"),BigDecimal.ZERO));
        assertEquals(StoreException.Reason.CALL_LIMIT,error.reason());
    }
}
