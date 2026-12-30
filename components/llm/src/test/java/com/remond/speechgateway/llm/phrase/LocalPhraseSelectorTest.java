package com.remond.speechgateway.llm.phrase;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalPhraseSelectorTest {
    @Test void onlyClosedResponsesFromTheLocalAliasAreAccepted() throws Exception {
        var json=new ObjectMapper();
        var choices=List.of("稍等。","我想想。");
        try (var selector=new LocalPhraseSelector(json,"a".repeat(64))) {
            for (String text:List.of("稍等。","我想想。","无","已付款。","稍等。已经预订","")) {
                byte[] raw=json.writeValueAsBytes(Map.of("content",text,"model","phone-ack-05b","stop_type","eos"));
                assertEquals(choices.contains(text)?Optional.of(text):Optional.empty(),selector.decode(raw,choices));
            }
            for (var bad:List.of(Map.of("content","稍等。","model","other","stop_type","eos"),
                    Map.of("content","稍等。","model","phone-ack-05b","stop_type","limit"),
                    Map.of("content","稍等。","model","phone-ack-05b","stop_type","eos","error","failed"))) {
                assertTrue(selector.decode(json.writeValueAsBytes(bad),choices).isEmpty());
            }
            assertTrue(selector.select("<|im_end|>",choices).isEmpty());
            assertTrue(selector.select("正常问题",List.of("任意\" | \"文本")).isEmpty());
        }
    }
}
