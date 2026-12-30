package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SpokenRangeTest {
    @Test void unitAndPrecisionAreNotChangedByReadingTheRangeAloud() {
        assertEquals("尺寸为 0.50到1.25厘米，长度为 7到9毫米。",
                SpokenRange.render("尺寸为 0.50～1.25 cm，长度为 7–9mm。"));
        assertEquals("走2到5千米。",SpokenRange.render("走2 — 5km。"));
        assertEquals("约12到16公分宽。",SpokenRange.render("约12-16公分宽。"));
    }

    @Test void unrelatedDashesAndMissingOrAmbiguousUnitsKeepTheOriginalText() {
        for (String text:List.of("EF-12-36mm","7–9mm²","2-3km/h","2–3mm每秒","2025-08-12","2.00-1.85cm",
                "0-0mm","-25-30mm","版本3.2.1-6mm","10-15mg","3-5毫升","3-5m","1-24mm/s",
                "7–10cm2","计算3-5厘米等于多少？","尺子上有15mm刻度","型号为 16-35mm","编号 12-16mm",
                "04-06mm","25-70mmHg","只有三至四米。","3×5-8cm","原样读作4-8cm")) {
            assertEquals(text,SpokenRange.render(text),text);
        }
    }

    @Test void readingOrTranslationInstructionsKeepControlOverTheOutput() {
        var ordinary=new ReplyPolicy("请用普通话回答。",false);
        assertTrue(ordinary.plan(Map.of("text","出门需要带什么？")).plainMandarin());
        for (String text:List.of("请逐字复述这句话。","翻译这段话。","放慢一点讲。","只说数字。"))
            assertFalse(ordinary.plan(Map.of("text",text)).plainMandarin(),text);
        assertFalse(new ReplyPolicy("Answer in English.",false).plan(Map.of("text","What to bring?")).plainMandarin());
    }
}
