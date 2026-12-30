package com.remond.speechgateway.provider.atd;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GptEvaluationTest {
    @Test void evaluationNeverBorrowsTheTelephoneProfile(){
        String ticket="c".repeat(64);
        var env=new java.util.HashMap<>(Map.of("MJSIP_ATD_GATEWAY_PROVIDER","openai","MJSIP_ATD_GATEWAY_MODE","eval-gpt",
                "MJSIP_ATD_GATEWAY_PORT","8790","MJSIP_ATD_EVAL_PIN",ticket,"MJSIP_ATD_DB_PROFILE","mjsip_eval_gpt"));
        var cap=new BigDecimal("0.05");
        assertTrue(AtdEvaluation.evaluationEnabled(env,ticket,cap));
        assertFalse(AtdEvaluation.evaluationEnabled(env,ticket,BigDecimal.ZERO));
        assertFalse(AtdEvaluation.evaluationEnabled(env,"a".repeat(64),cap));
        env.put("MJSIP_ATD_DB_PROFILE","mjsip_daily_gpt");
        assertFalse(AtdEvaluation.evaluationEnabled(env,ticket,cap));
    }
}
